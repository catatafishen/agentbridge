package com.github.catatafishen.agentbridge.psi.tools.file;

import com.github.catatafishen.agentbridge.attribution.PromptAttributionService;
import com.github.catatafishen.agentbridge.psi.DetachedUi;
import com.github.catatafishen.agentbridge.psi.EdtUtil;
import com.github.catatafishen.agentbridge.psi.FollowAgentScope;
import com.github.catatafishen.agentbridge.psi.PsiBridgeService;
import com.github.catatafishen.agentbridge.psi.ToolLayerSettings;
import com.github.catatafishen.agentbridge.psi.ToolUtils;
import com.github.catatafishen.agentbridge.psi.review.AgentEditSession;
import com.github.catatafishen.agentbridge.psi.tools.Tool;
import com.github.catatafishen.agentbridge.services.ToolRegistry;
import com.github.catatafishen.agentbridge.settings.McpServerSettings;
import com.intellij.codeInsight.actions.AbstractLayoutCodeProcessor;
import com.intellij.codeInsight.actions.OptimizeImportsProcessor;
import com.intellij.codeInsight.actions.ReformatCodeProcessor;
import com.intellij.codeInsight.hint.HintManager;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.EditorCustomElementRenderer;
import com.intellij.openapi.editor.Inlay;
import com.intellij.openapi.editor.ScrollType;
import com.intellij.openapi.editor.colors.EditorFontType;
import com.intellij.openapi.editor.markup.HighlighterLayer;
import com.intellij.openapi.editor.markup.HighlighterTargetArea;
import com.intellij.openapi.editor.markup.TextAttributes;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.TextEditor;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.util.ProgressIndicatorBase;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.util.Alarm;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.VisibleForTesting;

import java.awt.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Abstract base for file tools. Provides shared static utilities for
 * editor highlighting, agent label resolution, and deferred auto-format.
 */
public abstract class FileTool extends Tool {

    private static final Logger LOG = Logger.getInstance(FileTool.class);

    public static final Color HIGHLIGHT_EDIT = new Color(80, 160, 80, 40);
    public static final Color HIGHLIGHT_READ = new Color(80, 120, 200, 35);

    /**
     * File tools all accept a path argument, so they support the inside-project /
     * outside-project sub-permission split. Subclasses that don't take a path
     * (none currently) can override back to {@code false}.
     */
    @Override
    public boolean supportsPathSubPermissions() {
        return true;
    }

    // ── Deferred auto-format (per-project) ────────────────────────────────────

    private static final long AUTO_FORMAT_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);

    /**
     * Bound each processor invocation so a timeout retains only a small failed chunk instead of
     * restarting an arbitrarily large queue from the beginning on every retry.
     */
    @VisibleForTesting
    static final int AUTO_FORMAT_BATCH_SIZE = 10;

    /**
     * Files larger than this threshold skip import optimization during deferred auto-format.
     * Import optimization resolves every symbol reference to determine unused imports, so it
     * remains size-guarded even though the processor now runs off the EDT.
     */
    public static final long MAX_BYTES_FOR_OPTIMIZE_IMPORTS = 50 * 1024L;

    /**
     * Files larger than this threshold skip both import optimization and reformatting.
     */
    public static final long MAX_BYTES_FOR_REFORMAT = 100 * 1024L;

    /**
     * Weak project keys keep per-project queues and locks scoped to the project lifetime.
     * Access to the map itself is synchronized; each state protects its own ordered path set.
     */
    private static final Map<Project, AutoFormatState> AUTO_FORMAT_STATES =
        Collections.synchronizedMap(new WeakHashMap<>());

    public static void queueAutoFormat(Project project, String path) {
        if (project.isDisposed()) return;
        getOrCreateAutoFormatState(project).add(path);
    }

    /**
     * Flushes deferred formatting and returns only after the JetBrains processors and document
     * save have actually completed.
     *
     * <p>The processor pipeline must run on a background thread. Calling this method from the EDT
     * blocks the calling thread behind a modal progress dialog (see {@link #flushFromDispatchThread})
     * so the real outcome is reported instead of an unconditional {@code false}.
     */
    public static boolean flushPendingAutoFormat(Project project) {
        if (project.isDisposed()) {
            removeAutoFormatState(project);
            return false;
        }

        AutoFormatState state = getAutoFormatState(project);
        if (state == null || state.isIdle()) return true;

        if (ApplicationManager.getApplication().isDispatchThread()) {
            return flushFromDispatchThread(project, state);
        }

        return flushOnBackgroundThread(project, state);
    }

    /**
     * Runs the flush on a background thread while pumping a modal progress dialog on the calling
     * (dispatch) thread, so the EDT genuinely waits for the real result instead of returning
     * {@code false} the instant the work is handed off.
     *
     * <p>A naive {@code Future.get()} here would risk a deadlock: the layout processors apply
     * their changes via write actions, which are marshalled onto the EDT with {@code invokeAndWait}.
     * If the EDT were simply blocked in a plain future wait, it could never service that
     * {@code invokeAndWait} callback. {@link ProgressManager#runProcessWithProgressSynchronously}
     * nests an event-pumping loop for exactly this situation (and degrades to a plain synchronous
     * call in headless/test environments, where there is no dialog to pump for in the first place).
     */
    private static boolean flushFromDispatchThread(Project project, AutoFormatState state) {
        AtomicBoolean result = new AtomicBoolean(false);
        ProgressManager.getInstance().runProcessWithProgressSynchronously(
            () -> result.set(flushOnBackgroundThread(project, state)),
            "Applying deferred formatting",
            false,
            project);
        return result.get();
    }

    private static boolean flushOnBackgroundThread(Project project, AutoFormatState state) {
        return flushOnBackgroundThread(project, state, AUTO_FORMAT_TIMEOUT_NANOS);
    }

    @VisibleForTesting
    static boolean flushOnBackgroundThread(Project project, AutoFormatState state,
                                           long timeoutNanos) {
        long deadlineNanos = System.nanoTime() + timeoutNanos;
        try {
            if (!tryAcquireFlushLock(state, deadlineNanos)) {
                LOG.warn("Deferred auto-format timed out waiting for another flush");
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("Deferred auto-format interrupted while waiting for the flush lock");
            return false;
        }

        try {
            return flushWhileLocked(project, state, deadlineNanos);
        } finally {
            state.flushLock.unlock();
        }
    }

    private static boolean tryAcquireFlushLock(AutoFormatState state, long deadlineNanos)
        throws InterruptedException {
        long lockWaitNanos = deadlineNanos - System.nanoTime();
        return lockWaitNanos > 0
            && state.flushLock.tryLock(lockWaitNanos, TimeUnit.NANOSECONDS);
    }

    static boolean flushWhileLocked(Project project, AutoFormatState state,
                                    long deadlineNanos) {
        return flushWhileLocked(
            project,
            state,
            deadlineNanos,
            (paths, deadline) -> processAutoFormatBatch(project, paths, deadline));
    }

    @VisibleForTesting
    static boolean flushWhileLocked(Project project, AutoFormatState state,
                                    long deadlineNanos,
                                    AutoFormatBatchProcessor processor) {
        List<String> remainingPaths = List.of();
        try {
            while (!project.isDisposed()) {
                remainingPaths = remainingPaths.isEmpty() ? state.drain() : remainingPaths;
                if (remainingPaths.isEmpty()) {
                    return true;
                }
                if (interruptedBeforeProcessing(state, remainingPaths)) {
                    return false;
                }

                List<String> currentBatch = takeNextBatch(remainingPaths);
                BatchAttempt attempt = attemptBatch(processor, currentBatch, deadlineNanos);
                if (!attempt.succeeded()) {
                    List<String> survivors = survivorsAfterFailure(
                        state, remainingPaths, currentBatch, attempt.failureReason());
                    if (survivors == null) {
                        state.requeueFirst(remainingPaths);
                        return false;
                    }
                    remainingPaths = survivors;
                    continue;
                }

                state.clearFailures(currentBatch);
                remainingPaths = dropProcessedBatch(remainingPaths, currentBatch.size());
            }

            state.requeueFirst(remainingPaths);
            return false;
        } catch (ProcessCanceledException e) {
            state.requeueFirst(remainingPaths);
            LOG.warn("Deferred auto-format cancelled before completion");
            return false;
        } catch (RuntimeException e) {
            state.requeueFirst(remainingPaths);
            LOG.warn("Deferred auto-format failed; queued files were retained", e);
            return false;
        }
    }

    /**
     * Checks for interruption before starting a new batch. If interrupted, requeues the
     * remaining paths, restores the interrupt flag, and logs why the flush is bailing out.
     *
     * @return {@code true} if the caller should stop processing (interrupted), {@code false}
     * if it is safe to continue with the next batch
     */
    private static boolean interruptedBeforeProcessing(AutoFormatState state,
                                                       List<String> remainingPaths) {
        if (!Thread.currentThread().isInterrupted()) {
            return false;
        }
        state.requeueFirst(remainingPaths);
        Thread.currentThread().interrupt();
        LOG.warn("Deferred auto-format interrupted before processing");
        return true;
    }

    private static List<String> takeNextBatch(List<String> remainingPaths) {
        int batchSize = Math.min(AUTO_FORMAT_BATCH_SIZE, remainingPaths.size());
        return new ArrayList<>(remainingPaths.subList(0, batchSize));
    }

    private static List<String> dropProcessedBatch(List<String> remainingPaths, int batchSize) {
        return batchSize == remainingPaths.size()
            ? List.of()
            : new ArrayList<>(remainingPaths.subList(batchSize, remainingPaths.size()));
    }

    /**
     * Outcome of running a single batch through the {@link AutoFormatBatchProcessor}. Unifies
     * "processor threw" and "processor returned false" into a single shape so the caller has one
     * failure path (and one {@code failureReason}) to hand to {@link #survivorsAfterFailure}
     * instead of two near-duplicate try/catch and if-branches.
     */
    private record BatchAttempt(boolean succeeded, String failureReason) {
    }

    /**
     * Runs {@code processor.process} for the given batch, extracted into its own method so the
     * try/catch around a single processor call isn't nested inside the outer flush loop's
     * try/catch.
     */
    private static BatchAttempt attemptBatch(AutoFormatBatchProcessor processor,
                                             List<String> currentBatch, long deadlineNanos) {
        try {
            boolean succeeded = processor.process(currentBatch, deadlineNanos);
            return new BatchAttempt(succeeded, succeeded ? null : "it failed to format");
        } catch (RuntimeException e) {
            LOG.warn("Deferred auto-format failed; queued files were retained", e);
            return new BatchAttempt(false, "it threw during formatting");
        }
    }

    /**
     * After a batch fails, drops any path that has now failed
     * {@value AutoFormatState#MAX_CONSECUTIVE_FAILURES} times in a row (logging why) instead of
     * requeuing it forever. Without this, a single pathological file (one that always times out,
     * always throws, or never reaches a saved state) would sit at the head of the queue and get
     * retried -- and fail -- on every future flush attempt, permanently blocking every git
     * operation that depends on {@link #flushPendingAutoFormat}.
     *
     * @return the paths that should keep being processed in this same flush call (excluding any
     * just-dropped poisoned paths), so the loop can make forward progress without waiting for
     * an external retry; or {@code null} if nothing was dropped, meaning the caller should
     * requeue everything and report this attempt as incomplete, same as before this fix.
     */
    @Nullable
    private static List<String> survivorsAfterFailure(AutoFormatState state,
                                                      List<String> remainingPaths,
                                                      List<String> failedBatch,
                                                      String reason) {
        List<String> poisoned = state.recordFailuresAndFindPoisoned(failedBatch);
        if (poisoned.isEmpty()) return null;
        for (String path : poisoned) {
            LOG.warn("Deferred auto-format: giving up on '" + path + "' after "
                + AutoFormatState.MAX_CONSECUTIVE_FAILURES + " consecutive failures (" + reason
                + "); it will be saved as-is, without formatting.");
        }
        List<String> survivors = new ArrayList<>(remainingPaths);
        survivors.removeAll(poisoned);
        return survivors;
    }

    private static boolean processAutoFormatBatch(Project project, List<String> paths,
                                                  long deadlineNanos) {
        return runAutoFormatWithDeadline(
            deadlineNanos, indicator -> runAutoFormatBatch(project, paths, indicator));
    }

    @VisibleForTesting
    static boolean runAutoFormatWithDeadline(long deadlineNanos,
                                             AutoFormatBatchRunner runner) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
            LOG.warn("Deferred auto-format timed out before processing could start");
            return false;
        }

        ProgressIndicatorBase indicator = new ProgressIndicatorBase();
        ScheduledFuture<?> cancellation = com.intellij.util.concurrency.AppExecutorUtil
            .getAppScheduledExecutorService()
            .schedule(indicator::cancel, remainingNanos, TimeUnit.NANOSECONDS);
        AtomicBoolean completed = new AtomicBoolean(false);
        try {
            ProgressManager.getInstance().runProcess(
                () -> completed.set(runner.run(indicator)),
                indicator);
            if (indicator.isCanceled()) {
                LOG.warn("Deferred auto-format exceeded the 30-second deadline");
                return false;
            }
            return completed.get();
        } finally {
            cancellation.cancel(false);
        }
    }

    private static boolean runAutoFormatBatch(Project project, List<String> paths,
                                              ProgressIndicator indicator) {
        return runAutoFormatBatch(
            project,
            paths,
            indicator,
            (files, optimizeImports) ->
                runLayoutProcessor(project, files, optimizeImports, indicator),
            FileDocumentManager.getInstance());
    }

    @VisibleForTesting
    static boolean runAutoFormatBatch(Project project, List<String> paths,
                                      ProgressIndicator indicator,
                                      LayoutProcessorRunner runner,
                                      FileDocumentManager documentManager) {
        FormatPlan plan = createFormatPlan(project, paths, indicator);
        boolean formatted = runFormatProcessors(
            plan.optimizeAndReformat(),
            plan.reformatOnly(),
            runner);
        if (!formatted) return false;

        indicator.checkCanceled();
        return saveProcessedDocuments(
            documentManager, plan.documents(), paths.size());
    }

    @VisibleForTesting
    static boolean runFormatProcessors(List<PsiFile> optimizeAndReformat,
                                       List<PsiFile> reformatOnly,
                                       LayoutProcessorRunner runner) {
        if (!runner.run(optimizeAndReformat, true)) return false;
        return runner.run(reformatOnly, false);
    }

    @VisibleForTesting
    static boolean saveProcessedDocuments(FileDocumentManager documentManager,
                                          List<Document> documents,
                                          int processedPathCount) {
        documentManager.saveAllDocuments();
        for (Document document : documents) {
            if (documentManager.isDocumentUnsaved(document)) {
                LOG.warn("Deferred auto-format completed, but a processed document remained unsaved");
                return false;
            }
        }

        LOG.info("Deferred auto-format completed for " + processedPathCount + " queued file(s)");
        return true;
    }

    private static FormatPlan createFormatPlan(Project project, List<String> paths,
                                               ProgressIndicator indicator) {
        List<PsiFile> optimizeAndReformat = new ArrayList<>();
        List<PsiFile> reformatOnly = new ArrayList<>();
        List<Document> documents = new ArrayList<>();

        for (String path : paths) {
            indicator.checkCanceled();
            ResolvedFormatFile resolved = resolveFormatFile(project, path);
            if (resolved != null) {
                addToFormatPlan(resolved, optimizeAndReformat, reformatOnly, documents);
            }
        }

        return new FormatPlan(optimizeAndReformat, reformatOnly, documents);
    }

    @Nullable
    private static ResolvedFormatFile resolveFormatFile(Project project, String path) {
        VirtualFile virtualFile = ToolUtils.resolveVirtualFile(project, path);
        if (!isUsableFormatFile(virtualFile)) {
            if (virtualFile != null && virtualFile.isValid() && !virtualFile.isWritable()) {
                LOG.info("Deferred auto-format skipped (read-only): " + path);
            }
            return null;
        }

        long fileBytes = virtualFile.getLength();
        if (fileBytes > MAX_BYTES_FOR_REFORMAT) {
            LOG.info("Deferred auto-format skipped (file too large: "
                + fileBytes + " bytes): " + path);
            return null;
        }

        return ReadAction.nonBlocking(() -> {
                PsiFile psiFile = PsiManager.getInstance(project).findFile(virtualFile);
                if (psiFile == null) return null;
                Document document = FileDocumentManager.getInstance().getDocument(virtualFile);
                return new ResolvedFormatFile(psiFile, document, fileBytes);
            })
            .expireWith(project)
            .executeSynchronously();
    }

    @VisibleForTesting
    static boolean isUsableFormatFile(@Nullable VirtualFile virtualFile) {
        return virtualFile != null && virtualFile.isValid() && virtualFile.isWritable();
    }

    @VisibleForTesting
    static void addToFormatPlan(ResolvedFormatFile resolved,
                                List<PsiFile> optimizeAndReformat,
                                List<PsiFile> reformatOnly,
                                List<Document> documents) {
        if (resolved.document() != null) documents.add(resolved.document());
        if (resolved.fileBytes() <= MAX_BYTES_FOR_OPTIMIZE_IMPORTS) {
            optimizeAndReformat.add(resolved.psiFile());
        } else {
            reformatOnly.add(resolved.psiFile());
        }
    }

    private static boolean runLayoutProcessor(Project project, List<PsiFile> files,
                                              boolean optimizeImports,
                                              ProgressIndicator indicator) {
        if (files.isEmpty()) return true;

        PsiFile[] fileArray = files.toArray(new PsiFile[0]);
        AbstractLayoutCodeProcessor processor =
            new ReformatCodeProcessor(project, fileArray, null, false);
        if (optimizeImports) {
            processor = new OptimizeImportsProcessor(processor);
        }
        processor.setProcessAllFilesAsSingleUndoStep(false);
        return processor.processFilesUnderProgress(indicator);
    }

    private static AutoFormatState getOrCreateAutoFormatState(Project project) {
        synchronized (AUTO_FORMAT_STATES) {
            return AUTO_FORMAT_STATES.computeIfAbsent(project, ignored -> new AutoFormatState());
        }
    }

    @Nullable
    private static AutoFormatState getAutoFormatState(Project project) {
        synchronized (AUTO_FORMAT_STATES) {
            return AUTO_FORMAT_STATES.get(project);
        }
    }

    private static void removeAutoFormatState(Project project) {
        synchronized (AUTO_FORMAT_STATES) {
            AUTO_FORMAT_STATES.remove(project);
        }
    }

    @VisibleForTesting
    record ResolvedFormatFile(PsiFile psiFile, @Nullable Document document, long fileBytes) {
    }

    private record FormatPlan(List<PsiFile> optimizeAndReformat,
                              List<PsiFile> reformatOnly,
                              List<Document> documents) {
    }

    @FunctionalInterface
    interface AutoFormatBatchRunner {
        boolean run(ProgressIndicator indicator);
    }

    @FunctionalInterface
    interface AutoFormatBatchProcessor {
        boolean process(List<String> paths, long deadlineNanos);
    }

    @FunctionalInterface
    interface LayoutProcessorRunner {
        boolean run(List<PsiFile> files, boolean optimizeImports);
    }

    @VisibleForTesting
    static final class AutoFormatState {
        private final LinkedHashSet<String> pendingPaths = new LinkedHashSet<>();
        private final Map<String, Integer> failureCounts = new HashMap<>();
        @VisibleForTesting
        final ReentrantLock flushLock = new ReentrantLock();

        /**
         * A path that fails this many consecutive batch attempts is dropped instead of requeued
         * (see {@link #recordFailuresAndFindPoisoned}).
         */
        @VisibleForTesting
        static final int MAX_CONSECUTIVE_FAILURES = 2;

        void add(String path) {
            synchronized (pendingPaths) {
                pendingPaths.add(path);
            }
        }

        @VisibleForTesting
        boolean isIdle() {
            if (!flushLock.tryLock()) return false;
            try {
                return !hasPending();
            } finally {
                flushLock.unlock();
            }
        }

        private boolean hasPending() {
            synchronized (pendingPaths) {
                return !pendingPaths.isEmpty();
            }
        }

        List<String> drain() {
            synchronized (pendingPaths) {
                if (pendingPaths.isEmpty()) return List.of();
                List<String> paths = new ArrayList<>(pendingPaths);
                pendingPaths.clear();
                return paths;
            }
        }

        void requeueFirst(List<String> paths) {
            if (paths.isEmpty()) return;
            synchronized (pendingPaths) {
                LinkedHashSet<String> combined = new LinkedHashSet<>(paths);
                combined.addAll(pendingPaths);
                pendingPaths.clear();
                pendingPaths.addAll(combined);
            }
        }

        /**
         * Increments the consecutive-failure count for every path in {@code failedBatch} and
         * returns the subset that has now reached {@link #MAX_CONSECUTIVE_FAILURES}. Those paths
         * are considered permanently poisoned: the caller drops them instead of requeuing, and
         * their counters are cleared so a re-added path (e.g. edited again later) starts fresh.
         */
        List<String> recordFailuresAndFindPoisoned(List<String> failedBatch) {
            synchronized (pendingPaths) {
                List<String> poisoned = new ArrayList<>();
                for (String path : failedBatch) {
                    int count = failureCounts.merge(path, 1, Integer::sum);
                    if (count >= MAX_CONSECUTIVE_FAILURES) poisoned.add(path);
                }
                poisoned.forEach(failureCounts::remove);
                return poisoned;
            }
        }

        /**
         * Clears failure counters for a batch that just succeeded, so a file that failed once
         * (but recovered) doesn't carry stale failure history into some unrelated future edit.
         */
        void clearFailures(List<String> succeededBatch) {
            synchronized (pendingPaths) {
                succeededBatch.forEach(failureCounts::remove);
            }
        }
    }

    // ── Agent label ───────────────────────────────────────────────────────────

    /**
     * Returns a label like "ui-reviewer", "claude-sonnet-4.5", or "Agent" as fallback.
     */
    public static String agentLabel(Project project) {
        ToolLayerSettings settings = ToolLayerSettings.getInstance(project);
        return resolveLabel(settings.getActiveAgentLabel(), settings.getSelectedModel());
    }

    /**
     * Pure logic: picks the best label from an (agentLabel, modelName) pair.
     * Returns agentLabel if non-blank, else modelName if non-blank, else "Agent".
     */
    static String resolveLabel(String agentLabel, String modelName) {
        if (agentLabel != null && !agentLabel.isEmpty()) return agentLabel;
        return (modelName != null && !modelName.isEmpty()) ? modelName : "Agent";
    }

    // ── Follow file / editor highlighting ─────────────────────────────────────

    /**
     * Guard against reentrant navigate() calls. IntelliJ's navigate() pumps EDT events
     * while waiting for tab creation, which can dispatch another followFileIfEnabled.
     * Two overlapping tab insertions race inside JBTabsImpl.updateText() causing NPE.
     * Set on the project while a navigation is in progress, so there is one at a time per window.
     * EDT only.
     */
    private static final Key<Boolean> NAVIGATING = Key.create("agentbridge.followingFile");

    private static final long PROJECT_VIEW_COOLDOWN_MS = 5_000;
    private static volatile long lastProjectViewSelectMs;

    /**
     * Minimum interval between file-open navigations. When multiple tool calls
     * arrive in a burst (e.g. 10+ read_file calls within 1 second), each one
     * triggers {@code followFileIfEnabled}, which opens the file in the editor.
     * Opening a file triggers IntelliJ's VCS integration (git log, git blame for
     * annotations), and cascading git operations can block EDT for tens of seconds.
     *
     * <p>This cooldown ensures only the first file-open in a burst window actually
     * navigates; subsequent calls within the window are silently dropped. The
     * {@link #NAVIGATING} guard prevents <i>reentrant</i> calls within a single
     * EDT dispatch, but does not prevent sequential {@code invokeLater} dispatches
     * from opening many files in rapid succession — this cooldown fills that gap.
     *
     * <p><b>Incident reference:</b> 2026-05-09: 10+ simultaneous read_file calls
     * triggered VCS annotations on each file → git log (54s) + git blame (80s)
     * blocked EDT for 72 seconds → permanent JCEF OSR freeze.
     *
     * @see com.github.catatafishen.agentbridge.ui.EdtFreezeRecovery
     */
    private static final long FOLLOW_FILE_COOLDOWN_MS = 2_000;
    private static final AtomicLong lastFollowFileMs = new AtomicLong();

    /**
     * Notifies the {@link AgentEditSession} that a file is about to be modified.
     * Starts the session (if the review setting is enabled), captures a before-snapshot,
     * and sets the agent-edit marker so the session's document listener can distinguish
     * agent edits from unrelated changes (branch switches, IDE reformats, etc.).
     * <p>
     * <b>Callers must</b> invoke {@link #notifyEditComplete()} in a {@code finally} block
     * after the write completes.
     *
     * @param project the current project
     * @param vf      the virtual file about to be modified (may be null for new files)
     * @param doc     the document (used to read current content); may be null
     */
    public static void notifyBeforeEdit(Project project, VirtualFile vf, Document doc) {
        hideHintsTiedToTheText();
        AgentEditSession.markAgentEditStart();
        PromptAttributionService.agentEditStarted(project);
        AgentEditSession session = AgentEditSession.getInstance(project);
        session.ensureStarted();
        if (vf != null && doc != null) {
            session.captureBeforeContent(vf, doc.getText());
        }
    }

    /**
     * Hides editor hints that a text change dismisses anyway (for example "Import class? Alt+Enter").
     *
     * <p>Such a hint remembers the offsets it highlights. When an edit shrinks the document, the editor
     * resizes and repositions the hint <em>before</em> the hint manager's own document listener hides it,
     * and re-showing it adds a highlighter at the remembered offsets, which now lie past the end of the
     * document: {@code IllegalArgumentException: Invalid offsets} out of {@code LocalHintManager}, thrown
     * through our write command. Typing never hits this because a key press hides the hint first.
     *
     * <p>Hints are a Swing concern, so this is a no-op off the EDT.
     */
    private static void hideHintsTiedToTheText() {
        if (!ApplicationManager.getApplication().isDispatchThread()) return;
        HintManager.getInstance().hideHints(HintManager.HIDE_BY_TEXT_CHANGE, false, false);
    }

    /**
     * Clears the agent-edit marker after a tool's write operation completes.
     * Always call in a {@code finally} block paired with {@link #notifyBeforeEdit}.
     */
    public static void notifyEditComplete() {
        AgentEditSession.markAgentEditEnd();
        PromptAttributionService.agentEditFinished();
    }

    /**
     * Notifies the {@link AgentEditSession} that a new file was created.
     *
     * @param project the current project
     * @param path    the path of the newly created file
     */
    public static void notifyFileCreated(Project project, String path) {
        AgentEditSession session = AgentEditSession.getInstance(project);
        session.ensureStarted();
        session.registerNewFile(path);
    }

    /**
     * Notifies the {@link AgentEditSession} that a file is about to be deleted.
     *
     * @param project the current project
     * @param vf      the file about to be deleted
     */
    public static void notifyBeforeDelete(Project project, VirtualFile vf) {
        AgentEditSession session = AgentEditSession.getInstance(project);
        session.ensureStarted();
        if (vf != null && vf.isValid() && !vf.isDirectory()) {
            try {
                byte[] bytes = vf.contentsToByteArray();
                String content = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                session.captureBeforeContent(vf, content);
                session.registerDeletedFile(vf.getPath(), content);
            } catch (Exception e) {
                LOG.warn("Failed to capture content before delete: " + vf.getPath(), e);
            }
        }
    }

    /**
     * Opens the file in the editor if "Follow Agent Files" is enabled for this kind of operation.
     * Scrolls to the middle of [startLine, endLine] and briefly highlights the region.
     * {@link #HIGHLIGHT_READ} marks a read; any other colour (callers pass {@link #HIGHLIGHT_EDIT})
     * marks an edit, which is what decides whether the Follow Agent scope includes it.
     */
    public static void followFileIfEnabled(Project project, String pathStr, int startLine, int endLine,
                                           Color highlightColor, String actionLabel) {
        if (!ToolLayerSettings.getInstance(project).followsFiles(operationOf(highlightColor))) {
            LOG.debug("followFileIfEnabled skipped: Follow Agent off or out of scope for project " + project.getName());
            return;
        }

        long now = System.currentTimeMillis();
        long prev = lastFollowFileMs.get();
        if (now - prev < FOLLOW_FILE_COOLDOWN_MS
            || !lastFollowFileMs.compareAndSet(prev, now)) {
            LOG.info("followFileIfEnabled throttled: " + pathStr
                + " (cooldown " + FOLLOW_FILE_COOLDOWN_MS + "ms)");
            return;
        }

        preparseForNavigation(project, pathStr);

        EdtUtil.invokeLater(() -> {
            if (project.isDisposed()) return;
            if (project.getUserData(NAVIGATING) != null) {
                LOG.info("followFileIfEnabled skipped: already navigating for project " + project.getName());
                return;
            }
            VirtualFile vf = ToolUtils.resolveVirtualFile(project, pathStr);
            if (vf == null) {
                LOG.warn("followFileIfEnabled failed: file not found: " + pathStr);
                return;
            }

            // Don't steal focus when the user is actively typing in the chat prompt.
            boolean focus = !PsiBridgeService.isUserTypingInChat(project);
            int midLine = (startLine > 0 && endLine > 0)
                ? (startLine + endLine) / 2
                : Math.max(startLine, 1);
            commitBeforeOpening(project, vf);

            project.putUserData(NAVIGATING, Boolean.TRUE);
            DetachedUi.openFileAtLine(project, vf, midLine - 1, focus)
                .thenRun(() -> {
                    scrollAndHighlight(FileEditorManager.getInstance(project), vf,
                        startLine, endLine, midLine, highlightColor, actionLabel);
                    selectInProjectView(project, vf);
                })
                .whenComplete((done, failure) -> {
                    project.putUserData(NAVIGATING, null);
                    if (failure != null) LOG.warn("followFileIfEnabled failed for " + pathStr, failure);
                });
        });
    }

    /** The Follow Agent operation a follow highlight stands for: {@link #HIGHLIGHT_READ} is a read, anything else an edit. */
    static FollowAgentScope.Operation operationOf(Color highlightColor) {
        return HIGHLIGHT_READ.equals(highlightColor) ? FollowAgentScope.Operation.READ : FollowAgentScope.Operation.EDIT;
    }

    /**
     * Commits the file's document from this write-safe EDT runnable before the file is opened.
     * <p>
     * {@code navigate()} opens the editor synchronously, so the platform pumps the EDT while it waits and
     * restores the editor state (e.g. folding of a Markdown editor with preview) from a pumped coroutine
     * event that {@code TransactionGuard} does not treat as write-safe. If the document is still uncommitted,
     * which it is right after an agent edit, that restore commits it there and the platform logs
     * "Write-unsafe context! Model changes are allowed from write-safe contexts only". Committing here
     * first leaves nothing for the restore to commit.
     */
    private static void commitBeforeOpening(Project project, VirtualFile vf) {
        Document doc = FileDocumentManager.getInstance().getCachedDocument(vf);
        if (doc == null) return;
        PsiDocumentManager psiDocumentManager = PsiDocumentManager.getInstance(project);
        if (!psiDocumentManager.isCommitted(doc)) {
            psiDocumentManager.commitDocument(doc);
        }
    }

    /**
     * Parses the file's PSI off the EDT so that opening it does not have to. Restoring editor state for a
     * freshly opened file (e.g. Markdown with preview) logs "File should be parsed when changing editor state"
     * and can freeze the UI when the PSI is still unparsed on the EDT. No-op when called on the EDT.
     */
    private static void preparseForNavigation(Project project, String pathStr) {
        if (ApplicationManager.getApplication().isDispatchThread()) return;
        try {
            ApplicationManager.getApplication().runReadAction(() -> {
                VirtualFile vf = ToolUtils.resolveVirtualFile(project, pathStr);
                if (vf == null || vf.isDirectory()) return;
                PsiFile psi = PsiManager.getInstance(project).findFile(vf);
                if (psi != null) {
                    psi.getNode(); // forces the parse
                }
            });
        } catch (ProcessCanceledException e) {
            throw e;
        } catch (Exception e) {
            LOG.debug("Pre-parse before navigation failed: " + pathStr, e);
        }
    }

    /**
     * Scrolls the Project View tree to the given file if the Project tool window is already open.
     * Throttled to avoid excessive tree navigation during rapid file access.
     * Skipped entirely when the chat prompt has focus, and also skipped when the Project window
     * is not visible — we never force it open, to avoid hijacking the user's terminal or other panel.
     */
    private static void selectInProjectView(Project project, VirtualFile vf) {
        long now = System.currentTimeMillis();
        if (now - lastProjectViewSelectMs < PROJECT_VIEW_COOLDOWN_MS) return;
        if (PsiBridgeService.isUserTypingInChat(project)) return;
        lastProjectViewSelectMs = now;

        try {
            var twm = ToolWindowManager.getInstance(project);
            var tw = twm.getToolWindow("Project");
            // Only scroll the tree when the Project window is already open — don't force it
            // visible when the user is focused on a terminal or other non-project panel.
            if (tw == null || !tw.isVisible()) return;
            com.intellij.ide.projectView.ProjectView.getInstance(project).select(null, vf, false);
        } catch (Exception e) {
            LOG.debug("Project view select failed", e);
        }
    }

    private static void scrollAndHighlight(FileEditorManager fem, VirtualFile vf,
                                           int startLine, int endLine, int midLine,
                                           Color highlightColor, String actionLabel) {
        for (var fe : fem.getEditors(vf)) {
            if (fe instanceof TextEditor textEditor) {
                var editor = textEditor.getEditor();
                Document doc = editor.getDocument();
                int lineCount = doc.getLineCount();
                if (midLine - 1 < lineCount) {
                    int visibleLines = editor.getScrollingModel().getVisibleArea().height
                        / editor.getLineHeight();
                    int rangeLines = endLine - startLine + 1;
                    boolean fitsInViewport = startLine <= 0 || endLine <= 0 || rangeLines <= visibleLines;

                    if (fitsInViewport) {
                        int offset = doc.getLineStartOffset(Math.max(midLine - 1, 0));
                        editor.getCaretModel().moveToOffset(offset);
                        editor.getScrollingModel().scrollTo(
                            editor.offsetToLogicalPosition(offset), ScrollType.CENTER);
                    } else {
                        int topLine = Math.max(startLine - 2, 1);
                        int offset = doc.getLineStartOffset(Math.max(topLine - 1, 0));
                        editor.getCaretModel().moveToOffset(offset);
                        editor.getScrollingModel().scrollTo(
                            editor.offsetToLogicalPosition(offset), ScrollType.CENTER);
                    }

                    flashLineRange(editor, doc, startLine, endLine, highlightColor, actionLabel, textEditor);
                }
                break;
            }
        }
    }

    private static void flashLineRange(com.intellij.openapi.editor.Editor editor, Document doc,
                                       int startLine, int endLine,
                                       Color color, String actionLabel,
                                       TextEditor disposableParent) {
        int lineCount = doc.getLineCount();
        if (startLine <= 0 || endLine <= 0 || startLine > lineCount) return;

        // When a review session is active AND persistent highlights are enabled,
        // AgentEditHighlighter already marks edits persistently — skip the transient flash
        // to avoid double-marking. If persistent highlights are disabled, the flash is the
        // only visual feedback, so it must fire regardless of session state.
        Project project = editor.getProject();
        if (color == HIGHLIGHT_EDIT && project != null
            && AgentEditSession.getInstance(project).isActive()
            && McpServerSettings.getInstance(project).isShowReviewInEditor()) {
            return;
        }

        int hlStart = doc.getLineStartOffset(startLine - 1);
        int hlEnd = doc.getLineEndOffset(Math.min(endLine, lineCount) - 1);
        if (hlEnd <= hlStart) return;

        var attrs = new TextAttributes();
        attrs.setBackgroundColor(color);
        var markup = editor.getMarkupModel();
        var hl = markup.addRangeHighlighter(
            hlStart, hlEnd,
            HighlighterLayer.SELECTION - 1,
            attrs,
            HighlighterTargetArea.LINES_IN_RANGE);

        var inlay = editor.getInlayModel().addBlockElement(
            hlStart, true, true, 0, new AgentActionRenderer(actionLabel, color));

        var alarm = new Alarm(Alarm.ThreadToUse.SWING_THREAD, disposableParent);
        alarm.addRequest(() -> {
            try {
                markup.removeHighlighter(hl);
                if (inlay != null) inlay.dispose();
            } catch (Exception ignored) {
                // Safe to ignore: highlighter cleanup is non-critical
            }
        }, 2500);
    }

    /**
     * Renders a small label ("Agent is reading" / "Agent is editing") as a block inlay above
     * the highlighted region. Uses the same tint color as the range highlight.
     */
    private static class AgentActionRenderer implements EditorCustomElementRenderer {
        private final String text;
        private final Color bgColor;

        AgentActionRenderer(String text, Color bgColor) {
            this.text = text;
            this.bgColor = new Color(
                bgColor.getRed(), bgColor.getGreen(), bgColor.getBlue(),
                Math.min(bgColor.getAlpha() * 3, 255));
        }

        @Override
        public int calcWidthInPixels(@NotNull Inlay inlay) {
            var editor = inlay.getEditor();
            var metrics = editor.getContentComponent().getFontMetrics(
                editor.getColorsScheme().getFont(EditorFontType.PLAIN));
            return metrics.stringWidth(text) + 16;
        }

        @Override
        public int calcHeightInPixels(@NotNull Inlay inlay) {
            return inlay.getEditor().getLineHeight();
        }

        @Override
        public void paint(@NotNull Inlay inlay, @NotNull Graphics g,
                          @NotNull Rectangle targetRegion, @NotNull TextAttributes textAttributes) {
            var g2 = (Graphics2D) g;
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(bgColor);
            g2.fillRoundRect(targetRegion.x, targetRegion.y,
                targetRegion.width, targetRegion.height, 6, 6);
            var editor = inlay.getEditor();
            g2.setFont(editor.getColorsScheme().getFont(EditorFontType.PLAIN));
            g2.setColor(editor.getColorsScheme().getDefaultForeground());
            var metrics = g2.getFontMetrics();
            int textY = targetRegion.y + (targetRegion.height + metrics.getAscent() - metrics.getDescent()) / 2;
            g2.drawString(text, targetRegion.x + 8, textY);
        }
    }

    // ── Constructor ───────────────────────────────────────────────────────────

    static @NotNull String stripGitStatusLineEnding(@NotNull String output) {
        int end = output.length();
        while (end > 0) {
            char last = output.charAt(end - 1);
            if (last != '\n' && last != '\r') break;
            end--;
        }
        return output.substring(0, end);
    }

    /**
     * Parses a single line of git porcelain status output into a human-readable annotation.
     * The first char is the index (staging area) status, the second is the work-tree status.
     * Pure function — no IDE or git dependency.
     */
    static String parseGitPorcelainLine(@NotNull String porcelainLine) {
        if (porcelainLine.isEmpty()) return " [git: clean]";
        if (porcelainLine.length() < 2) return " [git: " + porcelainLine.trim() + "]";
        // Parse porcelain format: XY filename
        // X = index state, Y = work-tree state
        char indexState = porcelainLine.charAt(0);
        char workTreeState = porcelainLine.charAt(1);
        if (indexState == '?' && workTreeState == '?') return " [git: untracked]";
        if (indexState == 'A') return " [git: new file, staged]";
        if (indexState != ' ' && workTreeState == ' ') return " [git: staged]";
        if (indexState == ' ' && workTreeState == 'M') return " [git: modified, not staged]";
        if (indexState == 'M' && workTreeState == 'M') return " [git: partially staged]";
        if (workTreeState == 'D') return " [git: deleted]";
        return " [git: " + porcelainLine.substring(0, 2).trim() + "]";
    }

    /**
     * Resolves the git executable to an absolute path by probing well-known locations.
     * Falls back to the bare {@code "git"} command only as a last resort (PATH lookup).
     */
    private static String resolveGitExecutable() {
        for (String candidate : List.of(
            "/usr/bin/git",
            "/usr/local/bin/git",
            "/opt/homebrew/bin/git",
            "/opt/local/bin/git"
        )) {
            if (new java.io.File(candidate).canExecute()) {
                return candidate;
            }
        }
        return "git";
    }

    /**
     * Returns a short git status annotation for a file, e.g. "[git: modified, not staged]".
     * Runs a single git command via ProcessBuilder. Returns empty string on any error
     * or if the file is not in a git repo.
     * <p>
     * Antipattern (DESIGN-PRINCIPLES.md): ProcessBuilder for git commands. Should use
     * ChangeListManager.getInstance(project).getChange(virtualFile) instead. Kept because
     * ChangeListManager requires a VirtualFile lookup and VCS refresh that may not be available
     * immediately after file writes in the MCP tool flow.
     */
    protected static String getGitFileStatus(Project project, String pathStr) {
        String basePath = project.getBasePath();
        if (basePath == null) return "";

        try {
            ProcessBuilder pb = new ProcessBuilder(
                resolveGitExecutable(), "--no-pager", "status", "--porcelain", "--", pathStr);
            pb.directory(new java.io.File(basePath));
            pb.redirectErrorStream(true);
            pb.environment().put("GIT_TERMINAL_PROMPT", "0");
            Process p = pb.start();
            String output = stripGitStatusLineEnding(
                new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return "";
            }
            return parseGitPorcelainLine(output);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } catch (Exception e) {
            return "";
        }
    }

    protected @Nullable String guardExternalWrite(@NotNull String pathStr) {
        java.nio.file.Path absPath;
        try {
            java.nio.file.Path p = java.nio.file.Path.of(pathStr);
            if (p.isAbsolute()) {
                absPath = p.normalize();
            } else {
                String base = project.getBasePath();
                if (base == null) return null;
                absPath = java.nio.file.Path.of(base).resolve(pathStr).normalize();
            }
        } catch (Exception e) {
            return null;  // invalid path syntax — let subsequent logic handle it
        }

        com.github.catatafishen.agentbridge.psi.tools.project.ExternalDirRegistry registry =
            com.github.catatafishen.agentbridge.psi.tools.project.ExternalDirRegistry.getInstance(project);
        if (registry.isExternalPath(absPath.toString())) {
            return "Error: '" + pathStr + "' is inside an attached external directory. "
                + "External directories are read-only. Detach it first with detach_external_dir if you need to modify it.";
        }
        return null;
    }

    protected FileTool(Project project) {
        super(project);
    }

    @Override
    public @NotNull ToolRegistry.Category category() {
        return ToolRegistry.Category.FILE;
    }
}
