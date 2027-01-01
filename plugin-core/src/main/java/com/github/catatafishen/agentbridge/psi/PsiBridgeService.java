package com.github.catatafishen.agentbridge.psi;

import com.github.catatafishen.agentbridge.bridge.PermissionPromptProvider;
import com.github.catatafishen.agentbridge.bridge.PermissionPromptQueue;
import com.github.catatafishen.agentbridge.bridge.PermissionResponse;
import com.github.catatafishen.agentbridge.client.nested.NestedSessionPolicy;
import com.github.catatafishen.agentbridge.psi.review.EditApprovalDiffTabs;
import com.github.catatafishen.agentbridge.psi.tools.editor.CreateScratchFileTool;
import com.github.catatafishen.agentbridge.psi.tools.file.EditPreviewBuilder;
import com.github.catatafishen.agentbridge.psi.tools.project.ExternalDirRegistry;
import com.github.catatafishen.agentbridge.services.ActiveAgentManager;
import com.github.catatafishen.agentbridge.services.AgentNudgeService;
import com.github.catatafishen.agentbridge.services.AutopilotPolicy;
import com.github.catatafishen.agentbridge.services.McpCallContext;
import com.github.catatafishen.agentbridge.services.RunningToolCall;
import com.github.catatafishen.agentbridge.services.ToolCallRecord;
import com.github.catatafishen.agentbridge.services.ToolCallTracker;
import com.github.catatafishen.agentbridge.services.ToolDefinition;
import com.github.catatafishen.agentbridge.services.ToolPermission;
import com.github.catatafishen.agentbridge.services.ToolRegistry;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.components.ComponentManager;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.util.Computable;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.openapi.vfs.VfsUtilCore;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.util.concurrency.AppExecutorUtil;
import com.intellij.util.messages.Topic;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Executes MCP tool calls inside IntelliJ, providing PSI/AST-backed code intelligence.
 * Called directly by {@link com.github.catatafishen.agentbridge.services.McpProtocolHandler}
 * via Java method call — no HTTP required.
 */
@SuppressWarnings("java:S112") // generic exceptions are caught at the JSON-RPC dispatch level
@Service(Service.Level.PROJECT)
public final class PsiBridgeService implements Disposable {
    private static final Logger LOG = Logger.getInstance(PsiBridgeService.class);

    /**
     * Immutable data holder for a completed MCP tool call, passed to {@link ToolCallListener}.
     */
    public record ToolCallEvent(
        String toolName,
        long durationMs,
        boolean success,
        long inputSizeBytes,
        long outputSizeBytes,
        String clientId,
        @Nullable String category,
        @Nullable String errorMessage) {
    }

    /**
     * Listener notified after each MCP tool call completes.
     */
    @FunctionalInterface
    public interface ToolCallListener {
        void toolCalled(ToolCallEvent event);
    }

    /**
     * Listener notified to request focus restoration to the chat input.
     */
    public interface FocusRestoreListener {
        void restoreFocus();
    }

    /**
     * Project-level message bus topic for tool call events (fire-and-forget notifications).
     */
    public static final Topic<ToolCallListener> TOOL_CALL_TOPIC =
        Topic.create("PsiBridgeService.ToolCall", ToolCallListener.class);

    /**
     * Project-level message bus topic for requesting focus restoration to chat input.
     */
    public static final Topic<FocusRestoreListener> FOCUS_RESTORE_TOPIC =
        Topic.create("PsiBridgeService.FocusRestore", FocusRestoreListener.class);

    private static final Set<String> SYNC_TOOL_CATEGORIES = Set.of("FILE", "EDITING", "REFACTOR", "GIT");

    private static final String TOOL_REPLACE_SYMBOL_BODY = "replace_symbol_body";
    private static final String TOOL_INSERT_BEFORE_SYMBOL = "insert_before_symbol";
    private static final String TOOL_INSERT_AFTER_SYMBOL = "insert_after_symbol";
    /**
     * Size cap for the whole-file old/new texts embedded in an edit-preview Ask
     * bubble (they power the "Open in editor" diff view). Beyond it only the capped
     * diff and stats are sent, keeping the bubble payload and chat history bounded.
     */
    private static final int MAX_PREVIEW_FULL_TEXT_CHARS = 400_000;

    /**
     * Matches the "Context after edit (lines X-Y):" header written by WriteFileTool.
     */
    static final Pattern CONTEXT_LINES_PATTERN = Pattern.compile("Context after edit \\(lines (\\d+)-(\\d+)\\)");

    /**
     * Tools disabled in Rider because they depend on detailed PSI (which lives in
     * the ReSharper backend) or on JUnit-specific test infrastructure.
     */
    private static final Set<String> RIDER_DISABLED_TOOLS = Set.of(
        "search_symbols",          // classifyElement() fails on Rider's coarse PSI stubs
        "list_tests",              // scans for Java @Test annotations
        "run_tests",               // creates JUnit run configurations
        TOOL_REPLACE_SYMBOL_BODY,  // PSI symbol resolution too coarse
        TOOL_INSERT_BEFORE_SYMBOL, // PSI symbol resolution too coarse
        TOOL_INSERT_AFTER_SYMBOL   // PSI symbol resolution too coarse
    );

    /**
     * Tools disabled in CLion because they depend on semantic resolution and search that
     * the C++ Nova frontend does not provide. {@code ToolUtils.resolveNamedElement} requires
     * a {@link com.intellij.psi.PsiNameIdentifierOwner}, which Nova never produces for C++, and
     * the downstream subtype/caller searches have no C++ frontend executor — the C++ semantic
     * index lives in the clangd/Radler backend, not the IntelliJ platform. These tools either
     * fail to resolve the symbol or silently return empty (a false "no results"), so they are
     * removed to avoid presenting agents with broken tools. Verified empirically against a live
     * CLion Nova instance (see docs/bugs/issue-794-bug-inventory.md, "Live-CLion verification").
     */
    private static final Set<String> CLION_DISABLED_TOOLS = Set.of(
        "find_implementations", // resolveNamedElement requires PsiNameIdentifierOwner (absent on Nova)
        "get_type_hierarchy",   // DefinitionsScopedSearch has no C++ frontend executor
        "get_call_hierarchy"    // ReferencesSearch returns word-search fallback, not semantic callers
    );

    /**
     * Returns the IDs of tools that are disabled in Rider without resharper-mcp,
     * sorted alphabetically for consistent display order.
     */
    public static List<String> getRiderDisabledToolIds() {
        return RIDER_DISABLED_TOOLS.stream().sorted().toList();
    }

    /**
     * Returns the IDs of tools that are disabled in CLion (C++ Nova frontend),
     * sorted alphabetically for consistent display order.
     */
    public static List<String> getClionDisabledToolIds() {
        return CLION_DISABLED_TOOLS.stream().sorted().toList();
    }

    private final Map<String, ReentrantLock> toolLocks = new ConcurrentHashMap<>();
    private final java.util.concurrent.Semaphore writeToolSemaphore = new java.util.concurrent.Semaphore(1);
    private final WriteBatchCoordinator writeBatchCoordinator = new WriteBatchCoordinator(writeToolSemaphore);

    /**
     * Tracks the per-tool sync lock ({@link #toolLocks}) currently held by each mcp-http thread.
     * Set in {@link #callTool} before {@code syncLock.lock()}, cleared in the finally block.
     *
     * <p><b>Why exposed:</b> {@code AgentEditSession.awaitReviewCompletion} must release this
     * lock (as well as the write semaphore) while blocking for user review, otherwise a second
     * call to the same tool from another thread can deadlock: the second thread holds the
     * semaphore and waits for the syncLock, while the first thread holds the syncLock and
     * waits for the semaphore. A ThreadLocal makes the lock available without coupling
     * the tool API to lock management.</p>
     */
    private final ThreadLocal<ReentrantLock> currentSyncLock = new ThreadLocal<>();

    /**
     * Longest time an approved edit keeps the permission-prompt turn while it is applied (see
     * {@link #askUserPermission}). Edits apply in milliseconds; the cap only matters when the
     * write is stuck, and then the next prompt shows with a possibly stale preview rather than
     * never.
     */
    private static final long MAX_EDIT_TURN_HOLD_SECONDS = 30;

    /**
     * MCP worker threads currently blocked on a permission prompt; see {@link #isAwaitingUserPermission}.
     */
    private final Set<Thread> threadsAwaitingUserPermission = ConcurrentHashMap.newKeySet();

    /**
     * Returns the per-tool sync lock currently held by the calling thread, or {@code null}
     * if none is active. Used by {@link com.github.catatafishen.agentbridge.psi.review.AgentEditSession}
     * to release and re-acquire the lock around the blocking review wait.
     */
    @Nullable
    public ReentrantLock getCurrentSyncLock() {
        return currentSyncLock.get();
    }

    /**
     * Returns the global write-tool semaphore.
     *
     * <p><b>Why exposed:</b> {@code AgentEditSession.awaitReviewCompletion} needs to
     * temporarily release the semaphore while blocking for user review (up to 10 min).
     * Without this, the blocking wait starves all other tool calls. The semaphore is
     * released before the blocking {@code future.get()} and re-acquired afterward,
     * so the tool execution still finishes under the lock.</p>
     *
     * <p><b>Contract:</b> only call {@code release()} on this semaphore from a thread
     * that currently holds it (inside a tool's {@code execute()}).</p>
     */
    public java.util.concurrent.Semaphore getWriteToolSemaphore() {
        return writeToolSemaphore;
    }

    /**
     * Tracks whether the chat tool window is active. Created on first use, see
     * {@link #chatToolWindowActivity()}.
     */
    private ChatToolWindowActivity chatToolWindowActivity;
    private final Object chatToolWindowActivityLock = new Object();

    /**
     * Millisecond timestamp of the last change to the chat input text area.
     * Updated by {@link #notifyChatInputChanged}; read by {@link #isUserTypingInChat}.
     */
    private volatile long lastChatInputChangeMs = 0L;

    /**
     * Whether the chat input text area is currently empty.
     * Updated by {@link #notifyChatInputChanged}; read by {@link #isUserTypingInChat}.
     */
    private volatile boolean chatInputIsEmpty = true;

    private final Project project;
    private final ToolRegistry registry;
    private final Set<String> sessionAllowedTools =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    public PsiBridgeService(@NotNull Project project) {
        this.project = project;
        this.registry = ToolRegistry.getInstance(project);

        // Initialize services
        RunConfigurationService runConfigService = new RunConfigurationService(
            project, className -> ClassResolverUtil.resolveClass(project, className));

        // Register OO-style individual tool classes
        boolean hasJava = PlatformApiCompat.isPluginInstalled("com.intellij.modules.java");
        boolean isRider = PlatformApiCompat.isPluginInstalled("com.intellij.modules.rider");
        boolean isClion = PlatformApiCompat.isPluginInstalled("com.intellij.modules.clion");
        boolean hasKotlin = PlatformApiCompat.isPluginInstalled("org.jetbrains.kotlin");
        var allTools = new java.util.ArrayList<com.github.catatafishen.agentbridge.psi.tools.Tool>();
        allTools.addAll(com.github.catatafishen.agentbridge.psi.tools.git.GitToolFactory.create(project));
        allTools.addAll(com.github.catatafishen.agentbridge.psi.tools.file.FileToolFactory.create(project));
        allTools.addAll(com.github.catatafishen.agentbridge.psi.tools.navigation.NavigationToolFactory.create(project, hasJava));
        allTools.addAll(com.github.catatafishen.agentbridge.psi.tools.quality.QualityToolFactory.create(project, SonarQubeIntegration.isInstalled()));
        allTools.addAll(com.github.catatafishen.agentbridge.psi.tools.refactoring.RefactoringToolFactory.create(project, hasJava, hasKotlin));
        allTools.addAll(com.github.catatafishen.agentbridge.psi.tools.editing.EditingToolFactory.create(project));
        allTools.addAll(com.github.catatafishen.agentbridge.psi.tools.testing.TestingToolFactory.create(project));
        allTools.addAll(com.github.catatafishen.agentbridge.psi.tools.project.ProjectToolFactory.create(project, runConfigService, hasJava));
        allTools.addAll(com.github.catatafishen.agentbridge.psi.tools.infrastructure.InfrastructureToolFactory.create(project));
        allTools.addAll(com.github.catatafishen.agentbridge.psi.tools.terminal.TerminalToolFactory.create(project));
        allTools.addAll(com.github.catatafishen.agentbridge.psi.tools.editor.EditorToolFactory.create(project));
        allTools.addAll(com.github.catatafishen.agentbridge.psi.tools.debug.DebugToolFactory.create(project));
        allTools.addAll(com.github.catatafishen.agentbridge.psi.tools.notebook.NotebookToolFactory.create(project));

        allTools.addAll(com.github.catatafishen.agentbridge.psi.tools.memory.MemoryToolFactory.create(project));
        allTools.addAll(com.github.catatafishen.agentbridge.psi.tools.graph.GraphToolFactory.create(project));

        // JetBrains' built-in database MCP tools, proxied in-process.
        // Requires com.intellij.mcpServer (IJ 2026.1+) + AI Assistant plugin.
        // Degrades gracefully to an empty list when absent.
        allTools.addAll(com.github.catatafishen.agentbridge.psi.tools.database.proxy.JetBrainsProxyTool.createAll(project));

        // Rider's C#/C++ PSI lives in the ReSharper backend, not the IntelliJ frontend.
        // Symbol-based tools depend on detailed PSI that Rider doesn't provide, and testing
        // tools are JUnit-specific. Disable them to avoid confusing agents with broken tools.
        // When resharper-mcp is installed, proxy tools replace the disabled ones where possible.
        if (isRider) {
            String proxyToolId = null;
            if (com.github.catatafishen.agentbridge.psi.tools.rider.ReSharperMcpClient.isAvailable()) {
                // Replace the standard search_symbols (which uses classifyElement() that fails on
                // Rider's coarse PSI stubs) with the resharper-mcp proxy implementation.
                var proxyTool = new com.github.catatafishen.agentbridge.psi.tools.rider.RiderSearchSymbolsProxyTool(project);
                allTools.removeIf(t -> proxyTool.id().equals(t.id()));
                allTools.add(proxyTool);
                proxyToolId = proxyTool.id();
            }
            String keptId = proxyToolId;
            allTools.removeIf(tool -> RIDER_DISABLED_TOOLS.contains(tool.id()) && !tool.id().equals(keptId));
        }

        // CLion's C/C++ semantic model lives in the clangd/Radler backend, not the IntelliJ
        // frontend. The Nova PSI never produces the PsiNameIdentifierOwner that symbol resolution
        // requires, and subtype/caller search has no C++ frontend executor — so these tools fail
        // to resolve or silently return empty. Disable them to avoid presenting broken tools.
        if (isClion) {
            allTools.removeIf(tool -> CLION_DISABLED_TOOLS.contains(tool.id()));
        }

        registry.registerAll(allTools);
    }

    @SuppressWarnings("java:S1905") // Cast needed: IDE doesn't resolve Project→ComponentManager supertype
    public static PsiBridgeService getInstance(@NotNull Project project) {
        return ((ComponentManager) project).getService(PsiBridgeService.class);
    }

    /**
     * Clears the session-scoped "Allow for session" permission cache.
     * Called when the ACP session is closed or restarted.
     */
    public void clearSessionAllowedTools() {
        sessionAllowedTools.clear();
    }

    /**
     * Runs deferred auto-format and import optimization on all files modified during the turn.
     */
    public void flushPendingAutoFormat() {
        com.github.catatafishen.agentbridge.psi.tools.file.FileTool.flushPendingAutoFormat(project);
    }

    /**
     * Clears file access tracking (background tints in Project View) at end of turn.
     */
    public void clearFileAccessTracking() {
        FileAccessTracker.clear(project);
    }

    public ToolResult callTool(String toolName, JsonObject arguments) {
        return callTool(toolName, arguments, null);
    }

    public ToolResult callTool(String toolName, JsonObject arguments, @Nullable String toolUseId) {
        return callTool(toolName, arguments, toolUseId, null, null);
    }

    /**
     * Executes a tool, optionally using separate arguments for chip registry correlation.
     *
     * <p>When MCP pre-hooks modify the arguments (e.g. adding an {@code author} field),
     * the post-hook args differ from what the ACP client sees. Since the ACP side hashes
     * the <em>original</em> arguments, the chip registry must also hash the originals to
     * find a match. Pass the pre-hook snapshot as {@code originalArguments}; if {@code null},
     * {@code arguments} is used for both execution and correlation (no-hook path).</p>
     *
     * @param toolName          MCP tool name
     * @param arguments         post-hook arguments used for actual tool execution
     * @param toolUseId         optional tool-use ID for direct correlation (Claude)
     * @param originalArguments pre-hook arguments for hash-based correlation, or {@code null}
     * @param runningCall       handle through which the user can cancel this call, or {@code null}
     */
    public ToolResult callTool(String toolName, JsonObject arguments, @Nullable String toolUseId,
                               @Nullable JsonObject originalArguments, @Nullable RunningToolCall runningCall) {
        LOG.info("PSI Bridge: calling " + toolName + " with args: " + arguments);
        long inputSize = arguments != null ? arguments.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length : 0;

        ToolDefinition def = registry.findDefinition(toolName);
        if (def == null || !def.hasExecutionHandler()) {
            String err = "Unknown tool: " + toolName;
            fireToolCallEvent(toolName, System.currentTimeMillis(), false, inputSize, 0, null, err);
            return ToolResult.error(err);
        }

        String categoryName = def.category().name();
        long startMs = System.currentTimeMillis();
        boolean chatWasActive = isChatToolWindowActive(project);

        // Install a synchronous focus guard that reclaims keyboard focus whenever a
        // programmatic focus change during this tool call would otherwise steal focus
        // from the chat prompt. Without this, Swing APIs like openFile(vf, false) and
        // navigate(false) still transiently grab focus (JCEF's focus is invisible to
        // the Java KeyboardFocusManager, so Swing hands focus to the new editor), and
        // in-flight keystrokes leak into the editor before the 150ms delayed alarm
        // restores focus. User-initiated focus changes (mouse clicks, tab key) are
        // respected by the guard — only programmatic changes are reclaimed.
        FocusGuard focusGuard = chatWasActive ? FocusGuard.install(project) : null;
        boolean requiresSync = isSyncCategory(categoryName);
        boolean needsGlobalLock = def.needsWriteLock();
        boolean isWriteOp = needsGlobalLock && isWriteToolName(toolName);
        AtomicBoolean writeRegistered = new AtomicBoolean(false);
        // Permission-prompt turn kept by an approved edit until the edit is applied (see
        // askUserPermission); released at the latest when this call ends.
        AtomicReference<PermissionPromptQueue.Turn> promptTurn = new AtomicReference<>();

        // Use original (pre-hook) arguments for chip correlation when available
        JsonObject chipArgs = originalArguments != null ? originalArguments : arguments;

        ToolCallRequest req = new ToolCallRequest(
            toolName, def, arguments, toolUseId, chipArgs,
            inputSize, categoryName, startMs, chatWasActive, runningCall);

        try {
            String preflightError = acquireExecutionContext(req, isWriteOp, needsGlobalLock, writeRegistered, promptTurn);
            if (preflightError != null) return ToolResult.error(preflightError);

            return runToolExecution(req, requiresSync, needsGlobalLock, writeRegistered, promptTurn);
        } finally {
            releasePromptTurn(promptTurn);
            // Uninstall the focus guard after the tool completes so it does not interfere
            // with the restoreFocus() request fired from runToolExecution's finally block.
            if (focusGuard != null) focusGuard.uninstall();
        }
    }

    /**
     * Bundles all per-call parameters that {@link #acquireExecutionContext} and
     * {@link #runToolExecution} both need, avoiding long parameter lists.
     *
     * @param chipArgs pre-hook arguments for chip registry hash correlation (same content ACP sees)
     */
    private record ToolCallRequest(
        String toolName,
        ToolDefinition def,
        JsonObject arguments,
        @Nullable String toolUseId,
        JsonObject chipArgs,
        long inputSize,
        @Nullable String categoryName,
        long startMs,
        boolean chatWasActive,
        @Nullable RunningToolCall runningCall) {
    }

    /**
     * Handles the pre-execution phase: tool permission check, write-batch registration, and
     * global write-lock acquisition. These must happen in order, and <em>outside</em> the main
     * execution try-block so that a permission prompt (up to 120 s) does not hold the semaphore.
     *
     * @param writeRegistered updated to {@code true} when a write is registered so
     *                        {@link #runToolExecution} can clean it up on any exit path.
     * @param promptTurn      receives the permission-prompt turn an approved edit keeps
     *                        until it is applied; the caller releases it.
     * @return {@code null} on success, or an error string if setup fails (caller should return it).
     */
    @Nullable
    private String acquireExecutionContext(ToolCallRequest req,
                                           boolean isWriteOp, boolean needsGlobalLock,
                                           AtomicBoolean writeRegistered,
                                           AtomicReference<PermissionPromptQueue.Turn> promptTurn) {
        String denied = checkPluginToolPermission(req.toolName(), req.arguments(), promptTurn);
        if (denied != null) {
            fireToolCallEvent(req.toolName(), req.startMs(), false, req.inputSize(), 0, req.categoryName(), denied);
            return denied;
        }
        // Registered after the permission check but still before the write lock (the batch
        // contract): a write that is still waiting for the user's approval is not "pending", so
        // an earlier write's highlight drain never waits on the user's decision.
        if (isWriteOp) {
            writeBatchCoordinator.registerWrite();
            writeRegistered.set(true);
        }
        if (needsGlobalLock) {
            String lockError = acquireWriteLock(req.toolName(), req.startMs(), req.inputSize(), req.categoryName());
            if (lockError != null) {
                if (writeRegistered.getAndSet(false)) writeBatchCoordinator.unregisterWrite();
                return lockError;
            }
        }
        return null;
    }

    @SuppressWarnings("java:S2139") // intentional re-throw of ProcessCanceledException
    private ToolResult runToolExecution(ToolCallRequest req,
                                        boolean requiresSync, boolean needsGlobalLock,
                                        AtomicBoolean writeRegistered,
                                        AtomicReference<PermissionPromptQueue.Turn> promptTurn) {
        boolean success = true;
        String errorMessage = null;
        long outputSize = 0;
        AtomicBoolean semaphoreReleasedEarly =
            new AtomicBoolean(false);

        String filePathForHighlights = isWriteToolName(req.toolName()) ? extractFilePath(req.arguments()) : null;
        VirtualFile vfForHighlights = filePathForHighlights != null
            ? ToolUtils.resolveVirtualFile(project, filePathForHighlights) : null;
        long preWriteStamp = getDocumentStamp(vfForHighlights);

        ToolCallTracker tracker = ToolCallTracker.getInstance(project);
        ToolCallRecord callRecord = tracker.mcpRegister(
            req.toolName(), req.chipArgs(), req.def().kind().value(), req.toolUseId(), req.runningCall());

        try (DaemonWaiter daemonWaiter = filePathForHighlights != null
            ? new DaemonWaiter(project, vfForHighlights, preWriteStamp) : null) {

            ToolResult readinessFailure = checkToolReadiness(req, writeRegistered, tracker, callRecord);
            if (readinessFailure != null) {
                success = false;
                errorMessage = readinessFailure.contentOrEmpty();
                outputSize = errorMessage.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                return readinessFailure;
            }

            ToolResult toolResult = executeWithSyncLock(req.def(), req.arguments(), req.toolName(), requiresSync);
            // The approved edit is applied: let the next prompt build its preview from the
            // result. Released before the highlight drain below, which waits for queued writes.
            releasePromptTurn(promptTurn);
            if (writeRegistered.getAndSet(false)) writeBatchCoordinator.unregisterWrite();

            String content = appendHighlightsIfApplicable(
                req.toolName(), toolResult.contentOrEmpty(), daemonWaiter, filePathForHighlights, vfForHighlights, semaphoreReleasedEarly);
            // Nobody reads the result of a cancelled call, so leave the user's nudges for the next one.
            if (req.runningCall() == null || !req.runningCall().isAnswered()) {
                content = AgentNudgeService.appendNudgeToResult(content, AgentNudgeService.getInstance(project).consumePendingNudges());
            }
            if (toolResult.isError()) {
                success = false;
                errorMessage = content;
            }
            outputSize = content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            tracker.mcpComplete(callRecord.getRecordId(), content, !toolResult.isError());
            return toolResult.withContent(content);
        } catch (com.intellij.openapi.progress.ProcessCanceledException e) {
            // The instanceof + early-return pattern is intentional: splitting into a separate
            // catch for CannotRunReadActionException would trigger IntelliJ's "PCE inheritor
            // must be rethrown" inspection (CannotRunReadActionException extends PCE).
            if (e instanceof com.intellij.openapi.application.ex.ApplicationUtil.CannotRunReadActionException) { // NOSONAR java:S1193
                // IDE was temporarily busy — not a shutdown signal; return a retryable error.
                success = false;
                errorMessage = "Error: IDE is busy, please retry. " + e.getMessage();
                tracker.mcpComplete(callRecord.getRecordId(), errorMessage, false);
                return ToolResult.error(errorMessage);
            }
            // All other PCE variants signal IDE shutdown or project disposal — must rethrow.
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            success = false;
            errorMessage = "Error: Tool execution interrupted: " + req.toolName();
            tracker.mcpComplete(callRecord.getRecordId(), errorMessage, false);
            return ToolResult.error(errorMessage);
        } catch (Exception e) {
            LOG.warn("Tool call error: " + req.toolName(), e);
            success = false;
            String modalDetail = EdtUtil.describeModalBlocker();
            errorMessage = buildErrorWithModalDetail(
                formatBaseErrorMessage(e, modalDetail), modalDetail);
            tracker.mcpComplete(callRecord.getRecordId(), errorMessage, false);
            return ToolResult.error(errorMessage);
        } finally {
            releaseWriteLocks(writeRegistered, needsGlobalLock, semaphoreReleasedEarly);
            fireToolCallEvent(req.toolName(), req.startMs(), success, req.inputSize(), outputSize, req.categoryName(), errorMessage);
            if (req.chatWasActive() && isChatToolWindowActive(project)) {
                fireFocusRestoreEvent();
            }
        }
    }

    /**
     * Releases what a finished tool call still holds: its write registration, unless it was already
     * released after the tool ran, and the global write semaphore, unless the highlight drain released it early.
     */
    private void releaseWriteLocks(AtomicBoolean writeRegistered, boolean needsGlobalLock,
                                   AtomicBoolean semaphoreReleasedEarly) {
        if (writeRegistered.get()) writeBatchCoordinator.unregisterWrite();
        if (needsGlobalLock && !semaphoreReleasedEarly.get()) writeToolSemaphore.release();
    }

    /**
     * Checks whether the tool is ready to execute. If not, cleans up write registration
     * and records the failure in the tracker before returning an error result.
     *
     * @return {@code null} if the tool is ready to run, or a {@link ToolResult} error if not.
     */
    @Nullable
    private ToolResult checkToolReadiness(ToolCallRequest req,
                                          AtomicBoolean writeRegistered,
                                          ToolCallTracker tracker, ToolCallRecord callRecord) {
        String readinessError = ToolReadinessGate.checkReady(project, req.def());
        if (readinessError == null) return null;
        if (writeRegistered.getAndSet(false)) writeBatchCoordinator.unregisterWrite();
        tracker.mcpComplete(callRecord.getRecordId(), readinessError, false);
        return ToolResult.error(readinessError);
    }

    private ToolResult executeWithSyncLock(ToolDefinition def, JsonObject arguments,
                                           String toolName,
                                           boolean requiresSync) throws Exception {
        String argumentsHash = ToolCallTracker.computeHash(arguments);
        ReentrantLock syncLock = requiresSync
            ? toolLocks.computeIfAbsent(toolName, k -> new ReentrantLock())
            : null;
        if (syncLock != null) {
            syncLock.lock();
            currentSyncLock.set(syncLock);
        }
        try {
            return def.execute(arguments, argumentsHash);
        } finally {
            if (syncLock != null) {
                try {
                    syncLock.unlock();
                } finally {
                    currentSyncLock.remove();
                }
            }
        }
    }

    /**
     * Appends auto-highlights to a write result when appropriate.
     *
     * <p>If other writes are still pending, drains them first so the highlights reflect the
     * final document state. Sets {@code semaphoreReleasedEarly} so the caller's finally block
     * knows not to release the semaphore a second time.</p>
     *
     * @return the (possibly augmented) result string
     */
    private String appendHighlightsIfApplicable(
        String toolName, String result,
        @Nullable DaemonWaiter daemonWaiter,
        @Nullable String filePathForHighlights,
        @Nullable VirtualFile vfForHighlights,
        AtomicBoolean semaphoreReleasedEarly) throws InterruptedException {

        if (!isSuccessfulWrite(toolName, result) || daemonWaiter == null) return result;
        if (writeBatchCoordinator.hasPendingWrites()) {
            LOG.info("Auto-highlights: deferring for " + filePathForHighlights
                + " — draining " + writeBatchCoordinator.getPendingCount() + " pending write(s)");
            writeBatchCoordinator.drainPendingWrites();
            semaphoreReleasedEarly.set(true);
            return collectPostDrainHighlights(toolName, result, filePathForHighlights, vfForHighlights);
        }
        LOG.info("Auto-highlights: piggybacking on write to " + filePathForHighlights);
        return appendAutoHighlights(toolName, result, filePathForHighlights, daemonWaiter);
    }

    /**
     * Dynamically registers a tool at runtime. Used by MacroToolRegistrar
     * (experimental plugin variant) to add user-recorded macros as MCP tools.
     */
    public void registerTool(ToolDefinition toolDef) {
        registry.register(toolDef);
    }

    /**
     * Removes a dynamically registered tool.
     */
    public void unregisterTool(String id) {
        registry.unregister(id);
    }

    /**
     * Acquires the global write lock to serialize all non-readonly tool calls.
     * Returns null if acquired successfully, or an error message if the lock could not be acquired.
     */
    @Nullable
    private String acquireWriteLock(String toolName, long startTimeMs,
                                    long inputSizeBytes, @Nullable String category) {
        try {
            if (!writeToolSemaphore.tryAcquire(60, TimeUnit.SECONDS)) {
                String err = "Error: IDE is busy processing another tool call. Please retry shortly.";
                fireToolCallEvent(toolName, startTimeMs, false, inputSizeBytes, 0, category, err);
                return err;
            }
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            String err = "Error: Interrupted waiting for write lock.";
            fireToolCallEvent(toolName, startTimeMs, false, inputSizeBytes, 0, category, err);
            return err;
        }
    }

    private void fireToolCallEvent(String toolName, long startTimeMs, boolean success,
                                   long inputSizeBytes, long outputSizeBytes,
                                   @Nullable String category, @Nullable String errorMessage) {
        long duration = System.currentTimeMillis() - startTimeMs;
        String clientId = ActiveAgentManager.getInstance(project).getActiveProfileId();
        try {
            ToolCallEvent event = new ToolCallEvent(
                toolName, duration, success, inputSizeBytes, outputSizeBytes,
                clientId, category, errorMessage);
            PlatformApiCompat.syncPublisher(project, TOOL_CALL_TOPIC).toolCalled(event);
        } catch (Exception e) {
            LOG.debug("Failed to fire tool call event", e);
        }
    }

    private void fireFocusRestoreEvent() {
        try {
            PlatformApiCompat.syncPublisher(project, FOCUS_RESTORE_TOPIC)
                .restoreFocus();
        } catch (Exception e) {
            LOG.debug("Failed to fire focus restore event", e);
        }
    }

    /**
     * Checks if the AgentBridge chat tool window is currently active (has focus).
     * <p>
     * Thread-safe and never waits: on the EDT the state is read directly; on any other thread the
     * state kept current by {@link ChatToolWindowActivity} is returned. Every tool call asks this
     * from a tool thread, so it must not cost a round trip to the EDT.
     */
    public static boolean isChatToolWindowActive(@NotNull Project project) {
        PsiBridgeService service = getInstance(project);
        if (service == null) return false;
        return service.chatToolWindowActivity().isActive();
    }

    /**
     * Created on first use rather than in the constructor: it subscribes to the project's message
     * bus and to keyboard focus changes, which a service instance that never runs a tool call does
     * not need.
     */
    private @NotNull ChatToolWindowActivity chatToolWindowActivity() {
        synchronized (chatToolWindowActivityLock) {
            if (chatToolWindowActivity == null) {
                chatToolWindowActivity = ChatToolWindowActivity.install(project, this);
            }
            return chatToolWindowActivity;
        }
    }

    /**
     * Notifies the service that the chat input text area content has changed.
     * Called by {@link com.github.catatafishen.agentbridge.ui.ChatToolWindowContent}
     * from the prompt's document listener. Thread-safe (only writes volatile fields).
     *
     * @param project the current project
     * @param isEmpty whether the input is now empty
     */
    public static void notifyChatInputChanged(@NotNull Project project, boolean isEmpty) {
        PsiBridgeService service = getInstance(project);
        if (service == null) return;
        service.lastChatInputChangeMs = System.currentTimeMillis();
        service.chatInputIsEmpty = isEmpty;
    }

    /**
     * Returns {@code true} if the user is actively composing a message in the chat input:
     * the chat tool window is active, the input is non-empty, and the content changed
     * within the last 10 seconds.
     *
     * <p>Use this to suppress "follow agent" UI side effects (e.g. opening the Find tool
     * window) that would interrupt the user mid-keystroke, while still allowing those
     * effects when the input is idle or empty (the user is watching, not typing).</p>
     */
    public static boolean isUserTypingInChat(@NotNull Project project) {
        if (!isChatToolWindowActive(project)) return false;
        PsiBridgeService service = getInstance(project);
        if (service == null) return false;
        if (service.chatInputIsEmpty) return false;
        return (System.currentTimeMillis() - service.lastChatInputChangeMs) < 10_000L;
    }

    /**
     * Checks the configured permission for a plugin tool call.
     * Returns null if the call is allowed, or an error message string if it is denied/rejected.
     * For ASK, injects a permission bubble into the chat panel and blocks until user responds.
     * Falls back to a modal dialog if the chat panel is unavailable (no JCEF, etc.).
     *
     * @param promptTurn receives the prompt turn when an approved edit keeps it (see
     *                   {@link #askUserPermission}); untouched otherwise
     */
    @Nullable
    private String checkPluginToolPermission(String toolName, JsonObject arguments,
                                             AtomicReference<PermissionPromptQueue.Turn> promptTurn) {
        ToolPermission perm = resolvePluginPermission(toolName, arguments);
        if (perm == ToolPermission.ALLOW) return null;

        if (perm == ToolPermission.DENY) {
            LOG.info("PSI Bridge: DENY for tool " + toolName);
            return "Error: Permission denied: tool '" + toolName + "' is disabled in Tool Permissions settings.";
        }

        if (AutopilotPolicy.apply(perm, isAutopilotSelected()) == ToolPermission.ALLOW) {
            LOG.info("PSI Bridge: autopilot allowed " + toolName);
            return null;
        }

        // Session-scoped allow: if user previously chose "Allow for session", skip the prompt
        if (sessionAllowedTools.contains(toolName)) {
            LOG.info("PSI Bridge: session-allowed for " + toolName);
            return null;
        }

        // A nested session is unattended: nobody is there to answer the prompt, so it would only
        // stall until the timeout and then fail anyway. Refuse at once, and say why.
        String nestedDenial = NestedSessionPolicy.denialForAsk(McpCallContext.current(), toolName);
        if (nestedDenial != null) {
            LOG.info("PSI Bridge: ASK for " + toolName + " denied, the call belongs to a nested session");
            return nestedDenial;
        }

        // ASK: show a permission bubble in the chat panel and block until user responds
        return askUserPermission(toolName, arguments, promptTurn);
    }

    /**
     * Asks the user once it is this call's turn in the project's {@link PermissionPromptQueue}:
     * agents that run tool calls in parallel would otherwise show several approval cards and
     * diff tabs at once. The 120 s prompt timeout starts only when the prompt is shown.
     * <p>
     * An edit ({@link EditPreviewBuilder#isPreviewableTool}) the user approved in a prompt keeps the turn
     * (handed over through {@code promptTurn}) until its edit is applied, so the next prompt's
     * diff preview is built from the file after this edit rather than before it. The hold is
     * capped at {@link #MAX_EDIT_TURN_HOLD_SECONDS}: a write stuck on the write lock or the EDT
     * must not block every later approval. Every other outcome, including a call that skipped
     * the prompt because the tool became session-allowed while it waited, releases the turn
     * here as soon as it is decided.
     */
    @Nullable
    private String askUserPermission(String toolName, JsonObject arguments,
                                     AtomicReference<PermissionPromptQueue.Turn> promptTurn) {
        Thread worker = Thread.currentThread();
        threadsAwaitingUserPermission.add(worker);
        try {
            PermissionPromptQueue.Turn turn;
            try {
                turn = PermissionPromptQueue.getInstance(project).awaitTurn();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "Error: Permission request interrupted for tool '" + toolName + "'.";
            }
            boolean keepTurn = false;
            try {
                // A prompt answered while this call waited may have allowed the tool for the
                // session ("Allow Session" / "Allow Always"); do not ask again.
                if (sessionAllowedTools.contains(toolName)) return null;
                String denied = promptUserForPermission(toolName, arguments);
                keepTurn = denied == null && EditPreviewBuilder.isPreviewableTool(toolName);
                if (keepTurn) {
                    promptTurn.set(turn);
                    AppExecutorUtil.getAppScheduledExecutorService()
                        .schedule(turn::close, MAX_EDIT_TURN_HOLD_SECONDS, TimeUnit.SECONDS);
                }
                return denied;
            } finally {
                if (!keepTurn) turn.close();
            }
        } finally {
            threadsAwaitingUserPermission.remove(worker);
        }
    }

    /**
     * Whether {@code worker} is blocked on the user: queued behind earlier permission prompts or
     * showing its own. {@code McpProtocolHandler} does not count that time as tool run time, so the
     * "tool is still running" dialog never pops up over an approval card. {@code null} → false.
     */
    public boolean isAwaitingUserPermission(@Nullable Thread worker) {
        return worker != null && threadsAwaitingUserPermission.contains(worker);
    }

    private static void releasePromptTurn(AtomicReference<PermissionPromptQueue.Turn> promptTurn) {
        PermissionPromptQueue.Turn turn = promptTurn.getAndSet(null);
        if (turn != null) turn.close();
    }

    @Nullable
    private String promptUserForPermission(String toolName, JsonObject arguments) {
        ToolDefinition entry = registry.findById(toolName);
        String displayName = entry != null ? entry.displayName() : toolName;
        String reqId = UUID.randomUUID().toString();

        String resolvedQuestion = entry != null ? entry.resolvePermissionQuestion(arguments) : null;
        JsonObject context = new JsonObject();
        context.addProperty("question", resolvedQuestion != null ? resolvedQuestion
            : "Can I use " + displayName + "?");
        if (arguments != null) context.add("args", arguments);
        EditPreviewBuilder.Preview preview = appendEditPreviewArgs(context, toolName, arguments);
        String argsJson = context.toString();

        PermissionPromptProvider promptProvider =
            PermissionPromptProvider.getInstance(project);

        // Opt-in auto-open: same setting and tab lifecycle as the ACP edit approvals —
        // when a previewable diff exists and the chat panel will show the prompt
        // (promptProvider non-null; the modal-dialog fallback cannot resolve the tab),
        // show it in the editor area alongside the chat card. This method runs on the
        // pooled MCP worker thread, so hop to the EDT (open() touches
        // FileEditorManager). The tab is keyed by reqId and closed on every
        // resolution path the chat panels already implement, plus the failure exits
        // below (the request was answered without the user, like AcpClient does).
        if (preview != null && promptProvider != null
            && ActiveAgentManager
            .getEditApprovalAutoDiff(project)) {
            final EditPreviewBuilder.Preview p = preview;
            ApplicationManager.getApplication().invokeLater(() -> {
                if (project.isDisposed()) return;
                EditApprovalDiffTabs
                    .getInstance(project)
                    .open(project, reqId, p.path(), p.oldText(), p.newText());
            }, ModalityState.any());
        }

        PermissionResponse response;
        try {
            response = promptProvider != null
                ? askViaChatPanel(displayName, reqId, argsJson, promptProvider)
                : askViaModalDialog(displayName, arguments);
        } catch (TimeoutException e) {
            LOG.info("PSI Bridge: ASK timed out for " + toolName);
            retireUnansweredPrompt(reqId, preview, promptProvider);
            return "Error: Permission request timed out for tool '" + toolName + "'.";
        } catch (InterruptedException | ExecutionException e) {
            Thread.currentThread().interrupt();
            retireUnansweredPrompt(reqId, preview, promptProvider);
            return "Error: Permission request interrupted for tool '" + toolName + "'.";
        }

        return switch (response) {
            case ALLOW_ALWAYS -> {
                ActiveAgentManager.getInstance(project).getSettings().setToolPermission(toolName, ToolPermission.ALLOW);
                sessionAllowedTools.add(toolName);
                LOG.info("PSI Bridge: ASK approved permanently for " + toolName);
                yield null;
            }
            case ALLOW_SESSION -> {
                sessionAllowedTools.add(toolName);
                LOG.info("PSI Bridge: ASK approved for session for " + toolName);
                yield null;
            }
            case ALLOW_ONCE -> {
                LOG.info("PSI Bridge: ASK approved (once) for " + toolName);
                yield null;
            }
            default -> {
                LOG.info("PSI Bridge: ASK denied by user for " + toolName);
                yield "Error: Permission denied by user for tool '" + toolName + "'.";
            }
        };
    }

    /**
     * Adds the edit-preview args ({@code path}, {@code diff}, {@code diffAdded},
     * {@code diffRemoved}, {@code oldText}, {@code newText}) to the Ask bubble
     * context for {@code write_file}/{@code edit_text}/{@code create_scratch_file} calls, so both chat panels
     * render the same collapsible diff card the ACP edit approvals show. Returns
     * the preview that was rendered ({@code null} for non-previewable calls) so the
     * caller can apply the auto-open setting. Runs on the pooled MCP worker thread
     * (this method's caller), which is the correct place for the VFS/Document read.
     * The args are added to a copy — the original arguments object stays untouched
     * because the tool executes from it after the prompt resolves. Any failure or
     * non-previewable call leaves the context as-is (plain parameter rows), never
     * blocking the permission ask.
     */
    private @Nullable EditPreviewBuilder.Preview appendEditPreviewArgs(
        JsonObject context, String toolName, @Nullable JsonObject arguments) {
        if (!EditPreviewBuilder.isPreviewableTool(toolName)) return null;
        if (arguments == null) return null;
        try {
            JsonObject editArgs = CreateScratchFileTool.TOOL_ID.equals(toolName)
                ? CreateScratchFileTool.toWriteFileArgs(arguments) : arguments;
            if (editArgs == null) return null;
            String path = EditPreviewBuilder.targetPath(editArgs);
            if (path == null || path.isBlank()) return null;
            String currentText = readCurrentFileText(path);
            if (UNREADABLE_FILE.equals(currentText)) return null;
            EditPreviewBuilder.Preview preview =
                EditPreviewBuilder.buildPreview(editArgs, currentText);
            if (preview == null) return null;
            String diff = EditPreviewBuilder.boundedDiff(preview.oldText(), preview.newText());
            if (diff == null) return null;
            context.add("args", previewCardArgs(arguments, preview, diff));
            return preview;
        } catch (Exception e) {
            LOG.warn("PSI Bridge: edit preview failed for " + toolName, e);
            return null;
        }
    }

    /**
     * The bubble args for an edit preview card: the call's small arguments plus the card's path, diff and texts.
     */
    private JsonObject previewCardArgs(JsonObject arguments, EditPreviewBuilder.Preview preview, String diff) {
        int[] stats = EditPreviewBuilder.changeStats(preview.oldText(), preview.newText());
        JsonObject args = new JsonObject();
        // The card fully represents the edit payload, so the bulky args whose
        // content it already shows are dropped from the k/v rows (the ACP path
        // never sends them either — its bubble context carries only card args).
        // Small scalar flags stay visible; they affect what the edit will do.
        Set<String> cardAbsorbed = Set.of(
            "old_str", "new_str", "content", "start_line", "end_line", "file", "name");
        for (var e : arguments.entrySet()) {
            if (!cardAbsorbed.contains(e.getKey())) {
                args.add(e.getKey(), e.getValue());
            }
        }
        // The card header shows path + stats; full texts power the editor diff
        // ("Open in editor"). Only added when the diff card actually renders so
        // the panels can skip the corresponding k/v rows unconditionally. The
        // full texts are dropped for huge targets so the bubble payload and chat
        // history stay bounded — the capped diff and stats still render the card.
        args.addProperty("path", preview.path());
        args.addProperty("diff", diff);
        args.addProperty("diffAdded", stats[0]);
        args.addProperty("diffRemoved", stats[1]);
        long fullTextSize = (preview.oldText() != null ? preview.oldText().length() : 0)
            + preview.newText().length();
        if (fullTextSize <= MAX_PREVIEW_FULL_TEXT_CHARS) {
            if (preview.oldText() != null) {
                args.addProperty("oldText", preview.oldText());
            }
            args.addProperty("newText", preview.newText());
            // Web-panel auto-open signal: the card clicks its own "Open in editor"
            // button on render when the setting is on (same flag the ACP path sets).
            if (ActiveAgentManager.getEditApprovalAutoDiff(project)) {
                args.addProperty("autoOpenDiff", true);
            }
        }
        return args;
    }

    /**
     * Retires a permission request that failed without a user decision (timeout, interrupt): the
     * tool call already got its error, so the chat card must stop accepting answers and the
     * auto-opened editor diff tab, if any, must close.
     */
    private void retireUnansweredPrompt(String reqId, @Nullable EditPreviewBuilder.Preview preview,
                                        @Nullable PermissionPromptProvider promptProvider) {
        if (project.isDisposed()) return;
        if (promptProvider != null) promptProvider.expirePermissionPrompt(reqId);
        if (preview != null) EditApprovalDiffTabs.getInstance(project).close(project, reqId);
    }

    /**
     * Current content of the file the edit targets: the live Document when the file
     * is open in the IDE (the tool edits the Document, so disk content would show a
     * stale diff), the disk content otherwise, {@code null} for a file that does not
     * exist. Unreadable-but-existing files are reported via the sentinel so the
     * preview never mistakes them for new files. Must run off the EDT (pooled MCP
     * worker thread); only the VFS lookup and Document read happen under the read
     * action — disk I/O stays outside it so pending write actions are not stalled.
     */
    private static final String UNREADABLE_FILE = "\u0000__agentbridge_unreadable__";

    private @Nullable String readCurrentFileText(@NotNull String path) {
        VirtualFile vf = PlatformApiCompat.readActionCompute(
            () -> ToolUtils.resolveVirtualFile(project, path));
        if (vf == null) return null;
        String docText = PlatformApiCompat.readActionCompute(() -> {
            Document doc =
                FileDocumentManager.getInstance().getDocument(vf);
            return doc != null ? doc.getText() : null;
        });
        if (docText != null) return docText;
        try {
            return VfsUtilCore.loadText(vf);
        } catch (Exception e) {
            return UNREADABLE_FILE;
        }
    }

    @NotNull
    private PermissionResponse askViaChatPanel(
        String displayName, String reqId, String argsJson,
        PermissionPromptProvider promptProvider)
        throws TimeoutException, InterruptedException, ExecutionException {
        CompletableFuture<PermissionResponse> future =
            new CompletableFuture<>();
        EdtUtil.invokeLater(() ->
            promptProvider.showPermissionPrompt(reqId, displayName, argsJson, future::complete)
        );
        return future.get(120, TimeUnit.SECONDS);
    }

    @NotNull
    private PermissionResponse askViaModalDialog(
        String displayName, @Nullable JsonObject arguments)
        throws TimeoutException, InterruptedException, ExecutionException {
        // Must NOT use EdtUtil.invokeAndWait here: the modal detector in EdtUtil.pollUntilDone
        // detects the dialog it just opened and throws after ~1.5 s, leaving the dialog open
        // as an orphan. Use invokeLater + CompletableFuture instead so the background thread
        // waits for the user's actual response without triggering the modal blocker check.
        String message = "<html><b>Allow: " + StringUtil.escapeXmlEntities(displayName) + "</b><br><br>"
            + buildArgSummary(arguments != null ? arguments : new JsonObject()) + "</html>";
        CompletableFuture<Integer> choiceFuture = new CompletableFuture<>();
        ApplicationManager.getApplication().invokeLater(() -> {
            int choice = Messages.showYesNoDialog(
                project, message, "Tool Permission Request",
                "Allow", "Deny", Messages.getQuestionIcon()
            );
            choiceFuture.complete(choice);
        }, ModalityState.defaultModalityState());
        int choice = choiceFuture.get(120, TimeUnit.SECONDS);
        return choice == Messages.YES
            ? PermissionResponse.ALLOW_ONCE
            : PermissionResponse.DENY;
    }

    private boolean isAutopilotSelected() {
        String stored = ActiveAgentManager.getInstance(project)
            .getSettings().getSessionOptionValue(AutopilotPolicy.OPTION_KEY);
        return AutopilotPolicy.isAutopilot(stored);
    }

    private ToolPermission resolvePluginPermission(String toolName, JsonObject arguments) {
        ToolLayerSettings settings = ToolLayerSettings.getInstance(project);
        ToolDefinition entry = registry.findById(toolName);
        if (entry != null && entry.supportsPathSubPermissions()) {
            String path = extractPathArg(arguments);
            if (path != null && !path.isEmpty()) {
                boolean inside = isInsideProject(path);
                return settings.resolveEffectivePermission(toolName, inside);
            }
        }
        return settings.getToolPermission(toolName);
    }

    @Nullable
    static String extractPathArg(JsonObject args) {
        for (String key : new String[]{"path", "file", "file1", "file2"}) {
            if (args.has(key) && args.get(key).isJsonPrimitive()) {
                return args.get(key).getAsString();
            }
        }
        return null;
    }

    /**
     * Returns true if the path is inside the project root, OR inside any currently attached
     * external directory. Attached external dirs require External permission only for the
     * {@code attach_external_dir} call itself; subsequent reads must not re-prompt.
     */
    private boolean isInsideProject(String path) {
        if (isPathUnderBase(path, project.getBasePath())) return true;
        ExternalDirRegistry externalDirs = ExternalDirRegistry.getInstance(project);
        return externalDirs != null && externalDirs.isExternalPath(path);
    }

    /**
     * Returns true if the given path (absolute or relative) falls under the given base path,
     * or if either is null/non-absolute (treating such cases as in-project for safety).
     */
    public static boolean isPathUnderBase(String path, @Nullable String basePath) {
        if (basePath == null) return true;
        java.io.File f = new java.io.File(path);
        if (!f.isAbsolute()) return true;
        try {
            return f.getCanonicalPath().startsWith(new java.io.File(basePath).getCanonicalPath());
        } catch (java.io.IOException e) {
            return true;
        }
    }

    static String buildArgSummary(JsonObject args) {
        if (args.isEmpty()) return "No arguments.";
        StringBuilder sb = new StringBuilder("<table>");
        int count = 0;
        for (Map.Entry<String, JsonElement> e : args.entrySet()) {
            if (count++ >= 5) {
                sb.append("<tr><td colspan='2'>…</td></tr>");
                break;
            }
            String val = e.getValue().isJsonPrimitive()
                ? e.getValue().getAsString() : e.getValue().toString();
            if (val.length() > 100) val = val.substring(0, 97) + "…";
            sb.append("<tr><td><b>").append(StringUtil.escapeXmlEntities(e.getKey()))
                .append(":</b>&nbsp;</td><td>").append(StringUtil.escapeXmlEntities(val))
                .append("</td></tr>");
        }
        sb.append("</table>");
        return sb.toString();
    }

    /**
     * Returns true if the tool name is a write operation that should get auto-highlights.
     */
    static boolean isWriteToolName(String toolName) {
        return switch (toolName) {
            case "write_file", "edit_text",
                 TOOL_REPLACE_SYMBOL_BODY, TOOL_INSERT_BEFORE_SYMBOL,
                 TOOL_INSERT_AFTER_SYMBOL -> true;
            default -> false;
        };
    }

    static boolean isSuccessfulWrite(String toolName, String result) {
        return switch (toolName) {
            case "write_file", "edit_text" ->
                result.startsWith("Edited:") || result.startsWith("Written:") || result.startsWith("Created:");
            case TOOL_REPLACE_SYMBOL_BODY -> result.startsWith("Replaced lines ");
            case TOOL_INSERT_BEFORE_SYMBOL -> result.startsWith("Inserted ") && result.contains(" before ");
            case TOOL_INSERT_AFTER_SYMBOL -> result.startsWith("Inserted ") && result.contains(" after ");
            default -> false;
        };
    }

    static boolean requiresFreshAutoHighlights(String toolName) {
        return isWriteToolName(toolName);
    }

    static boolean shouldAppendAutoHighlights(String toolName, boolean analysisFinished) {
        return !requiresFreshAutoHighlights(toolName) || analysisFinished;
    }

    @Nullable
    static String extractFilePath(JsonObject arguments) {
        if (arguments.has("path")) return arguments.get("path").getAsString();
        return null;
    }

    /**
     * Formats the combined write result and highlight output.
     * Returns the write result unchanged if highlights are null.
     */
    static String formatHighlightResult(@NotNull String writeResult, @Nullable String highlights) {
        return highlights != null
            ? writeResult + "\n\n--- Highlights (auto) ---\n" + highlights
            : writeResult;
    }

    /**
     * Builds the base error message for an exception, avoiding the ugly {@code "Error: null"}
     * output when {@link Throwable#getMessage()} is null or blank.
     * <p>
     * When a modal dialog is detected as the cause, returns a dedicated message so
     * the agent knows the call was blocked rather than failing internally. Otherwise
     * falls back to the exception class simple name.
     */
    static String formatBaseErrorMessage(@NotNull Throwable e, @NotNull String modalDetail) {
        String msg = e.getMessage();
        if (msg != null && !msg.isBlank() && !"null".equals(msg)) {
            return "Error: " + msg;
        }
        if (!modalDetail.isEmpty()) {
            return "Error: Operation blocked by modal dialog";
        }
        return "Error: " + e.getClass().getSimpleName();
    }

    /**
     * Builds an error message, optionally including modal dialog detail and a hint
     * to use the interact_with_modal tool.
     */
    static String buildErrorWithModalDetail(@NotNull String baseError, @NotNull String modalDetail) {
        if (!modalDetail.isEmpty()) {
            return baseError + "\n" + modalDetail.trim()
                + "\nUse the interact_with_modal tool to respond to the dialog.";
        }
        return baseError;
    }

    /**
     * Returns true if the given category name identifies a synchronous (serialized) tool category.
     */
    static boolean isSyncCategory(@Nullable String categoryName) {
        return categoryName != null && SYNC_TOOL_CATEGORIES.contains(categoryName);
    }

    /**
     * Computes how much additional sleep time is needed for the daemon debounce to settle.
     * Returns a non-positive value if no more sleep is needed.
     */
    static long computeExtraSleep(long lastFinishedAt, long settleMs, long now) {
        return (lastFinishedAt + settleMs) - now;
    }

    /**
     * Returns the document's current modification stamp for the given file,
     * or -1 if the document is not loaded or the file is null.
     * Must be called inside a read action (or from EDT); wraps itself if needed.
     */
    private static long getDocumentStamp(@Nullable VirtualFile vf) {
        if (vf == null) return -1L;
        return ApplicationManager.getApplication().runReadAction((Computable<Long>) () -> {
            Document doc =
                FileDocumentManager.getInstance().getDocument(vf);
            return doc != null ? doc.getModificationStamp() : -1L;
        });
    }

    private String appendAutoHighlights(
        String toolName, String writeResult, String path, DaemonWaiter preWriteWaiter) {
        VirtualFile vf = ToolUtils.resolveVirtualFile(project, path);
        // Snapshot whether the file was open BEFORE we do anything, so the finally block
        // knows whether to close it. (followFileIfEnabled uses invokeLater so the open may not
        // be visible yet — we intentionally use the current state here.)
        boolean wasAlreadyOpen = vf != null && ApplicationManager.getApplication().runReadAction(
            (Computable<Boolean>) () ->
                com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).isFileOpen(vf));

        ToolLayerSettings settings = ToolLayerSettings.getInstance(project);
        // A write is an edit: with Follow Agent scoped to reads, the file is handled as if it were off.
        boolean followAgent = settings.followsFiles(FollowAgentScope.Operation.EDIT);
        boolean allowTransient = settings.getAllowTransientFileOpens();

        if (!wasAlreadyOpen && !followAgent && !allowTransient) {
            // Both Follow Agent Files and Allow Temporary File Opens are off.
            // Skip auto-highlights entirely to prevent any background file open.
            return writeResult +
                "\n\nNote: Auto-highlights skipped — \"Open files temporarily for code quality data\" " +
                "is disabled in AgentBridge → UI/UX settings.";
        }

        boolean requireFreshAnalysis = requiresFreshAutoHighlights(toolName);
        if (requireFreshAnalysis && vf == null) {
            LOG.info("Auto-highlights: skipping replace_symbol_body diagnostics for an unresolved file");
            return writeResult;
        }
        // The daemon only analyzes editors that are showing. When the editor area is hidden (a maximized
        // tool window, for example), opening the file would not trigger a pass, so every write would wait
        // out the full daemon timeout. get_highlights analyzes a closed file on demand instead.
        boolean analyzeOnDemand = vf != null && analyzeOnDemand(wasAlreadyOpen, editorAreaVisibility());
        try (DaemonWaiter activeWaiter = analyzeOnDemand ? null : resolveActiveWaiter(
            preWriteWaiter, vf, path, requireFreshAnalysis)) {
            if (activeWaiter == null) {
                LOG.info("Auto-highlights: editor area hidden, analyzing " + path + " on demand");
                return collectHighlights(toolName, writeResult, path, true);
            }
            if (vf != null && !isShownInEditor(vf)) {
                // Open, but in a tab that is not visible: no pass will come, and get_highlights reads the
                // cached results, which predate the write.
                LOG.info("Auto-highlights: " + path + " is not visible in an editor, not waiting for the daemon");
                return collectHighlights(toolName, writeResult, path, false);
            }
            return waitAndCollectHighlights(toolName, writeResult, path, activeWaiter);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return writeResult;
        } catch (Exception e) {
            LOG.info("Auto-highlights after write failed: " + e.getMessage());
            return writeResult;
        } finally {
            // Close the file if we transiently opened it for daemon analysis.
            // Condition: file was not open before (we may have opened it via resolveActiveWaiter)
            //            AND Follow Agent does not follow edits (when it does, the file should remain open).
            // When the early-return above fires (both settings off), this is a no-op because
            // resolveActiveWaiter was never called, so no file was opened.
            if (!wasAlreadyOpen && vf != null && !followAgent) {
                closeFileSilently(vf);
            }
        }
    }

    /**
     * Collects highlights after a write batch drain. Creates a fresh {@link DaemonWaiter}
     * because the original waiter (created before this write) may have already settled on
     * an intermediate daemon pass that does not reflect the final document state.
     * <p>
     * Uses {@code postDrainStamp = getDocumentStamp(vf) - 1} so the fresh waiter only
     * accepts daemon passes that analyzed the document at its current (post-all-writes)
     * version. Explicitly restarts the daemon to ensure a new analysis pass fires.
     */
    private String collectPostDrainHighlights(
        String toolName,
        String writeResult,
        String path,
        @Nullable VirtualFile vf) {

        if (vf == null) vf = ToolUtils.resolveVirtualFile(project, path);
        if (vf == null) return writeResult;

        // Use stamp - 1 so the waiter accepts passes where currentStamp >= postDrainStamp.
        // The check is "reject if currentStamp <= preWriteStamp", so stamp - 1 accepts
        // the current stamp itself while rejecting all prior versions.
        long postDrainStamp = getDocumentStamp(vf) - 1;

        VirtualFile target = vf;
        try (DaemonWaiter freshWaiter = new DaemonWaiter(project, vf, postDrainStamp)) {
            // Explicitly restart daemon analysis to guarantee a fresh pass fires after
            // all writes. replace_symbol_body starts that pass synchronously so a queued
            // pre-write event cannot be accepted before the restart is issued.
            if (requiresFreshAutoHighlights(toolName)) {
                restartDaemonAnalysis(target);
            } else {
                ApplicationManager.getApplication().invokeLater(() -> {
                    com.intellij.psi.PsiFile psiFile =
                        com.intellij.psi.PsiManager.getInstance(project).findFile(target);
                    if (psiFile != null) {
                        com.intellij.codeInsight.daemon.DaemonCodeAnalyzer.getInstance(project)
                            .restart(psiFile, "Agent: re-analyzing after write batch drain");
                    }
                });
            }

            return waitAndCollectHighlights(toolName, writeResult, path, freshWaiter);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return writeResult;
        } catch (Exception e) {
            LOG.info("Auto-highlights after batch drain failed: " + e.getMessage());
            return writeResult;
        }
    }

    /**
     * Shared logic: waits for the daemon to settle, then reads and appends highlights.
     */
    private String waitAndCollectHighlights(
        String toolName, String writeResult, String path, DaemonWaiter waiter) throws Exception {

        return collectHighlights(toolName, writeResult, path, waiter.await());
    }

    /**
     * Reads highlights through get_highlights and appends them to the write result.
     *
     * @param analysisFinished whether the highlights reflect the write: a daemon pass after it finished, or
     *                         the file is closed and get_highlights analyzes it on demand
     */
    private String collectHighlights(String toolName, String writeResult, String path, boolean analysisFinished)
        throws Exception {
        if (!shouldAppendAutoHighlights(toolName, analysisFinished)) {
            LOG.info("Auto-highlights: skipping stale diagnostics after replace_symbol_body");
            return writeResult;
        }

        ToolDefinition highlightDef = registry.findDefinition("get_highlights");
        if (highlightDef == null || !highlightDef.hasExecutionHandler()) return writeResult;

        JsonObject highlightArgs = new JsonObject();
        highlightArgs.addProperty("path", path);
        highlightArgs.addProperty("include_unindexed", true);
        // Auto-highlights are scoped to the edited line range, so the fix names stay short and
        // tell the agent straight away whether apply_quickfix can resolve what it just introduced.
        highlightArgs.addProperty("include_fixes", true);
        int[] lineRange = parseContextLineRange(writeResult);
        if (lineRange != null) {
            highlightArgs.addProperty("start_line", lineRange[0]);
            highlightArgs.addProperty("end_line", lineRange[1]);
        }
        String highlights = highlightDef.execute(highlightArgs);
        if (highlights != null) {
            LOG.info("Auto-highlights: appended " + highlights.split("\n").length + " lines for " + path);
        }

        return formatHighlightResult(writeResult, highlights);
    }

    /**
     * Extracts the edited line range from a write-tool result string.
     * Returns {@code [startLine, endLine]} (1-based, inclusive) if a
     * {@code "Context after edit (lines X-Y):"} header is present, or {@code null} otherwise.
     */
    static int @Nullable [] parseContextLineRange(String writeResult) {
        if (writeResult == null || writeResult.isEmpty()) return null;
        Matcher m = CONTEXT_LINES_PATTERN.matcher(writeResult);
        if (!m.find()) return null;
        int start = Integer.parseInt(m.group(1));
        int end = Integer.parseInt(m.group(2));
        if (start > end) return null;
        return new int[]{start, end};
    }

    private DaemonWaiter resolveActiveWaiter(
        DaemonWaiter preWriteWaiter,
        @Nullable VirtualFile vf,
        String path,
        boolean requireFreshAnalysis) {
        boolean alreadyOpen = vf != null
            && ApplicationManager.getApplication().runReadAction(
            (Computable<Boolean>) () -> com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).isFileOpen(vf));
        // A pre-write waiter without a target (the write created the file) cannot recognise the new
        // file's pass, so subscribe a fresh one for it.
        if (canReusePreWriteWaiter(alreadyOpen, requireFreshAnalysis, preWriteWaiter.hasTarget())) {
            return preWriteWaiter;
        }

        // Subscribe after the write and before restarting the daemon so a post-write pass, rather
        // than an in-flight pre-write pass, is required before highlights are read.
        preWriteWaiter.close();
        long postWriteStamp = requireFreshAnalysis ? getDocumentStamp(vf) - 1 : -1L;
        DaemonWaiter fresh = new DaemonWaiter(project, vf, postWriteStamp);
        if (alreadyOpen) {
            restartDaemonAnalysis(vf);
        } else {
            openFileSilently(vf, path);
        }
        return fresh;
    }

    private void restartDaemonAnalysis(@NotNull VirtualFile vf) {
        // Match get_compilation_errors' freshness sequence: restart synchronously after subscribing
        // so no queued pre-write daemon result can be mistaken for the replacement's diagnostics.
        ApplicationManager.getApplication().runReadAction(() -> {
            com.intellij.psi.PsiFile psiFile = com.intellij.psi.PsiManager.getInstance(project).findFile(vf);
            if (psiFile != null) {
                com.intellij.codeInsight.daemon.DaemonCodeAnalyzer.getInstance(project)
                    .restart(psiFile, "Agent: re-analyzing after replace symbol body");
            }
        });
    }

    /**
     * Opens {@code vf} (or resolves {@code path}) without stealing focus, so the daemon
     * re-analyzes the file and {@link #appendAutoHighlights} can report fresh highlights.
     * <p>
     * <b>Known limitation:</b> the stable {@code FileEditorManager.openFile(vf, false)} call
     * below occasionally logs a non-fatal {@code TransactionGuard} "Write-unsafe context"
     * error from the platform's internal blocking composite-open pump. There is no
     * stable-or-experimental API that avoids this: {@code requestOpenFile()} is
     * {@code @ApiStatus.Experimental} but is a pure passthrough to this same blocking call, and
     * the actual non-blocking knob ({@code FileEditorOpenOptions.waitForCompositeOpen}) is
     * {@code @ApiStatus.Internal}, which this project does not use. See
     * {@code docs/bugs/OPENFILE-TRANSACTIONGUARD-WARNING.md} for the full analysis and a
     * candidate JetBrains feature request.
     */
    private void openFileSilently(@Nullable VirtualFile vf, String path) {
        CompletableFuture<Void> opened = new CompletableFuture<>();
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater(() -> {
            try {
                VirtualFile target = vf != null
                    ? vf : ToolUtils.resolveVirtualFile(project, path);
                if (target == null) {
                    opened.complete(null);
                    return;
                }
                DetachedUi.openFile(project, target, false)
                    .thenRun(() -> restartDaemonAfterOpening(target))
                    .whenComplete((done, failure) -> completeWith(opened, failure));
            } catch (RuntimeException e) {
                opened.completeExceptionally(e);
            }
        });
        try {
            opened.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.info("openFileSilently interrupted for " + path);
        } catch (Exception e) {
            LOG.info("openFileSilently timed out or failed for " + path + ": " + e.getMessage());
        }
    }

    /**
     * Restarts daemon analysis explicitly, so it does not wait for its own heuristic scheduling. Avoids a timeout
     * in {@code DaemonWaiter.await()}.
     */
    private void restartDaemonAfterOpening(@NotNull VirtualFile file) {
        com.intellij.psi.PsiFile psiFile = com.intellij.psi.PsiManager.getInstance(project).findFile(file);
        if (psiFile != null) {
            com.intellij.codeInsight.daemon.DaemonCodeAnalyzer.getInstance(project)
                .restart(psiFile, "Agent: file opened for highlight analysis");
        }
    }

    private static void completeWith(@NotNull CompletableFuture<Void> future, @Nullable Throwable failure) {
        if (failure == null) {
            future.complete(null);
        } else {
            future.completeExceptionally(failure);
        }
    }

    /**
     * Whether an editor of {@code vf} is on screen. The daemon analyzes only showing editors, so for a file
     * open in a hidden tab or a hidden editor area no {@code daemonFinished} event will include it.
     */
    private boolean isShownInEditor(@NotNull VirtualFile vf) {
        return editorVisibilityOnEdt(() -> com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
            .getAllEditors(vf)) == EditorVisibility.SHOWN;
    }

    /**
     * Whether the editor area is on screen, judged by its selected editors.
     */
    private EditorVisibility editorAreaVisibility() {
        return editorVisibilityOnEdt(() -> com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
            .getSelectedEditors());
    }

    /**
     * Whether some editors are on screen; NO_EDITORS when there are none to judge by.
     */
    enum EditorVisibility {SHOWN, HIDDEN, NO_EDITORS}

    /**
     * Whether to skip opening a file that was not open and let get_highlights analyze it on demand: only when the
     * editor area is known to be off screen, since the daemon would not analyze a file opened there. With no
     * editor open the area cannot be judged, so the file is opened and then checked with {@link #isShownInEditor}.
     */
    static boolean analyzeOnDemand(boolean wasAlreadyOpen, @NotNull EditorVisibility editorArea) {
        return !wasAlreadyOpen && editorArea == EditorVisibility.HIDDEN;
    }

    /**
     * Whether the waiter subscribed before the write can report the post-write pass. Not when a fresh pass is
     * required, when the file was not open (it is opened and analyzed anew), or when the waiter has no target
     * because the write created the file.
     */
    static boolean canReusePreWriteWaiter(boolean alreadyOpen, boolean requireFreshAnalysis, boolean hasTarget) {
        return alreadyOpen && !requireFreshAnalysis && hasTarget;
    }

    private EditorVisibility editorVisibilityOnEdt(
        java.util.function.Supplier<com.intellij.openapi.fileEditor.FileEditor[]> editors) {
        java.util.concurrent.atomic.AtomicReference<EditorVisibility> result =
            new java.util.concurrent.atomic.AtomicReference<>(EditorVisibility.NO_EDITORS);
        EdtUtil.invokeAndWait(() -> {
            if (project.isDisposed()) return;
            com.intellij.openapi.fileEditor.FileEditor[] all = editors.get();
            if (all.length == 0) return;
            boolean showing = java.util.Arrays.stream(all).anyMatch(editor -> editor.getComponent().isShowing());
            result.set(showing ? EditorVisibility.SHOWN : EditorVisibility.HIDDEN);
        });
        return result.get();
    }

    /**
     * Closes {@code vf} in the editor, dispatching to the EDT if needed.
     * No-op if the file is not currently open.
     */
    private void closeFileSilently(@NotNull VirtualFile vf) {
        ApplicationManager.getApplication().invokeLater(() ->
            com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).closeFile(vf));
    }

    /**
     * Subscribes to {@code DaemonCodeAnalyzer.DaemonListener} and waits until daemon analysis
     * has settled for the target file.
     *
     * <h3>Why debounce instead of a single latch?</h3>
     * IntelliJ fires multiple consecutive {@code daemonFinished} events for a single edit:
     * <ol>
     *   <li>A fast built-in pass (syntax, annotations) — fires first, within ~300ms</li>
     *   <li>A slow external-annotator pass (e.g. SonarLint) — fires ~800ms later once the
     *       Sonar analysis server responds</li>
     * </ol>
     * A single {@link java.util.concurrent.CountDownLatch} would trigger on the first (fast) pass and
     * read highlights before SonarLint has updated the markup model with fresh results.
     * The debounce approach keeps resetting a timer on every {@code daemonFinished} event, only
     * proceeding once there has been 600ms of silence — ensuring all passes have settled.
     */
    private static final class DaemonWaiter implements AutoCloseable {

        /**
         * How long (ms) to wait after the last {@code daemonFinished} event before considering
         * analysis settled. 600ms is long enough to bridge the gap between IntelliJ's fast pass
         * and SonarLint's follow-up external-annotator pass.
         */
        private static final long SETTLE_MS = 600L;

        private final java.util.concurrent.CountDownLatch firstPassLatch =
            new java.util.concurrent.CountDownLatch(1);
        private volatile long lastFinishedAt = 0L;
        private final Runnable disconnect;
        private final boolean hasTarget;

        /**
         * @param preWriteStamp the document modificationStamp recorded BEFORE the write, or -1 to
         *                      accept any daemon pass (e.g. for freshly created files where the write
         *                      has already happened before this waiter is constructed).
         */
        DaemonWaiter(Project proj, @Nullable VirtualFile targetFile,
                     long preWriteStamp) {
            hasTarget = targetFile != null;
            disconnect = PlatformApiCompat.subscribeDaemonListener(proj,
                new com.intellij.codeInsight.daemon.DaemonCodeAnalyzer.DaemonListener() {
                    @Override
                    public void daemonFinished(
                        @NotNull java.util.Collection<? extends com.intellij.openapi.fileEditor.FileEditor> fileEditors) {
                        if (targetFile != null) {
                            boolean included = fileEditors.stream()
                                .anyMatch(fe -> targetFile.equals(fe.getFile()));
                            if (!included) return;

                            // Reject pre-write in-flight passes: only accept a daemon pass that
                            // analyzed a version of the document AFTER the write was applied.
                            if (preWriteStamp >= 0) {
                                long currentStamp = getDocumentStamp(targetFile);
                                if (currentStamp <= preWriteStamp) {
                                    LOG.info("Auto-highlights: ignoring pre-write daemon pass (stamp "
                                        + currentStamp + " <= " + preWriteStamp + ")");
                                    return;
                                }
                            }
                        }
                        // Without a target any finished pass counts. This must be handled here: the
                        // platform calls the no-argument daemonFinished() only from this method's
                        // default implementation, which this override replaces, so an override of the
                        // no-argument method never ran and a waiter without a target always timed out.
                        lastFinishedAt = System.currentTimeMillis();
                        firstPassLatch.countDown();
                    }
                });
        }

        /**
         * Whether this waiter watches a specific file. A waiter created before a write that creates the
         * file has none, so it cannot tell a pass over the new file from any other pass.
         */
        boolean hasTarget() {
            return hasTarget;
        }

        boolean await() throws InterruptedException {
            // Phase 1: wait for the first qualifying daemon pass (up to 5s)
            if (!firstPassLatch.await(5, TimeUnit.SECONDS)) {
                LOG.info("Auto-highlights: daemon wait timed out");
                return false;
            }
            LOG.info("Auto-highlights: first daemon pass completed, settling for external annotators");

            // Phase 2: sleep for SETTLE_MS — gives SonarLint (and other external annotators)
            // time to complete their follow-up pass and update the markup model.
            // Antipattern (DESIGN-PRINCIPLES.md): Thread.sleep blocks a thread. Kept here because
            // IntelliJ has no callback for "all external annotators finished" — polling is the only option.
            long snapshotAt = lastFinishedAt;
            Thread.sleep(SETTLE_MS);

            // If a second pass fired while we slept (e.g. SonarLint's external annotator),
            // wait out the remaining settle time from that latest event.
            if (lastFinishedAt != snapshotAt) {
                long extraSleep = computeExtraSleep(lastFinishedAt, SETTLE_MS, System.currentTimeMillis());
                if (extraSleep > 0) {
                    Thread.sleep(extraSleep);
                }
            }
            LOG.info("Auto-highlights: daemon settled");
            return true;
        }

        @Override
        public void close() {
            disconnect.run();
        }
    }

    @Override
    public void dispose() {
        // Nothing to dispose — tool handlers are stateless, lifecycle managed by IntelliJ
    }
}
