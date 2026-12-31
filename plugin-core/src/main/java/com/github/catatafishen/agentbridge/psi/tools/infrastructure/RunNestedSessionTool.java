package com.github.catatafishen.agentbridge.psi.tools.infrastructure;

import com.github.catatafishen.agentbridge.client.AbstractClient;
import com.github.catatafishen.agentbridge.client.ClientRegistry;
import com.github.catatafishen.agentbridge.client.nested.NestedSessionChatView;
import com.github.catatafishen.agentbridge.client.nested.NestedSessionJobs;
import com.github.catatafishen.agentbridge.client.nested.NestedSessionPolicy;
import com.github.catatafishen.agentbridge.client.nested.NestedSessionRunner;
import com.github.catatafishen.agentbridge.model.SessionUpdate;
import com.github.catatafishen.agentbridge.psi.tools.McpRequestDeadline;
import com.github.catatafishen.agentbridge.services.ActiveAgentManager;
import com.github.catatafishen.agentbridge.session.ContextUsageService;
import com.github.catatafishen.agentbridge.ui.BroadcastChatPanel;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.intellij.openapi.project.Project;
import com.intellij.util.concurrency.AppExecutorUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.stream.Collectors;

/**
 * Runs a prompt in a nested agent session of its own and returns the agent's final answer.
 *
 * <p>The session is a second client of the chosen agent, started next to the chat's own and closed
 * when the prompt is done. It is not meant to ask questions: the prompt tells the agent so, and the
 * agent's own permission requests are denied. It shows up in the chat as a sub-agent entry.
 *
 * <p>The session runs in the background ({@link NestedSessionJobs}). This call waits for it only up to
 * {@code timeout_seconds}, which an MCP client's own deadline caps; if the session is still running by then, the
 * reply carries its id and {@code read_nested_session} waits for it further. The session's own limit is
 * {@code max_runtime_seconds}.
 *
 * <p>Only one nested session runs per project at a time. That also stops a nested session from
 * starting another one, which would otherwise multiply agent processes without bound.
 */
public final class RunNestedSessionTool extends InfrastructureTool {

    private static final String PARAM_PROMPT = "prompt";
    private static final String PARAM_AGENT = "agent";
    private static final String PARAM_MODEL = "model";
    private static final String PARAM_DESCRIPTION = "description";
    private static final String PARAM_TIMEOUT = "timeout_seconds";
    private static final String PARAM_MAX_RUNTIME = "max_runtime_seconds";
    private static final int DEFAULT_TIMEOUT_SECONDS = 160;
    static final int DEFAULT_MAX_RUNTIME_SECONDS = 1800;
    static final int MAX_RUNTIME_SECONDS = 7200;
    private static final String DEFAULT_DESCRIPTION = "Nested session";

    private final NestedSessionJobs jobs;

    public RunNestedSessionTool(Project project) {
        this(project, new NestedSessionJobs(AppExecutorUtil::getAppExecutorService));
    }

    /**
     * @param jobs shared with {@link ReadNestedSessionTool}, which reads what this tool starts
     */
    public RunNestedSessionTool(Project project, @NotNull NestedSessionJobs jobs) {
        super(project);
        this.jobs = jobs;
    }

    @Override
    public @NotNull String id() {
        return NestedSessionPolicy.TOOL_ID;
    }

    @Override
    public @NotNull String displayName() {
        return "Run Nested Session";
    }

    @Override
    public @NotNull String description() {
        return "Run a prompt in a separate, nested agent session and return the agent's final answer. "
            + "Use it to hand a self-contained task (research, review, a multi-step change) to a fresh "
            + "session without filling your own context. The nested session is unattended: it cannot ask "
            + "questions, so the prompt must contain everything it needs, and its own permission requests "
            + "are denied. It may change files, like any agent. It appears in the chat as a sub-agent. "
            + "`agent` picks the agent (default: the active one); `model` and `description` are optional. "
            + "The session runs in the background. This call waits for it for `timeout_seconds` "
            + limits(DEFAULT_TIMEOUT_SECONDS, McpRequestDeadline.MAX_TIMEOUT_SECONDS) + ". If it is "
            + "still running then, the reply gives a session id and the session carries on: call "
            + NestedSessionPolicy.READ_TOOL_ID + " with that id to wait further, read the answer so far, or "
            + "cancel it. `max_runtime_seconds` " + limits(DEFAULT_MAX_RUNTIME_SECONDS, MAX_RUNTIME_SECONDS)
            + " is how long the session itself may run before it is stopped. "
            + "Only one nested session runs at a time. Returns the answer text, followed by a "
            + "`[Nested session usage]` line with the context use, token counts and cost when the agent "
            + "reports them, or an error that says why there is none.";
    }

    @Override
    public @NotNull Kind kind() {
        return Kind.OTHER;
    }

    @Override
    public boolean managesOwnTimeout() {
        return true;
    }

    /**
     * The session runs for minutes and its own tools write files, which need the global write semaphore. Holding
     * it here would make every write of the nested session wait for this call to end, and fail after 60 seconds.
     */
    @Override
    public boolean needsWriteLock() {
        return false;
    }

    @Override
    public @NotNull String permissionTemplate() {
        return "Run a nested {agent} session: {description}";
    }

    @Override
    public @NotNull JsonObject inputSchema() {
        return schema(
            Param.required(PARAM_PROMPT, TYPE_STRING,
                "The complete task for the nested session. It cannot ask follow-up questions."),
            Param.optional(PARAM_AGENT, TYPE_STRING,
                "Agent id to run it with, for example koog or copilot. Default: the active agent."),
            Param.optional(PARAM_MODEL, TYPE_STRING, "Model id. Default: the agent's own default."),
            Param.optional(PARAM_DESCRIPTION, TYPE_STRING, "Short title shown in the chat."),
            Param.optional(PARAM_TIMEOUT, TYPE_INTEGER,
                "Seconds this call waits for the session "
                    + limits(DEFAULT_TIMEOUT_SECONDS, McpRequestDeadline.MAX_TIMEOUT_SECONDS)
                    + ". The session keeps running after that."),
            Param.optional(PARAM_MAX_RUNTIME, TYPE_INTEGER,
                "Seconds the session itself may run "
                    + limits(DEFAULT_MAX_RUNTIME_SECONDS, MAX_RUNTIME_SECONDS) + ".")
        );
    }

    /**
     * The "(default X, at most Y)" suffix shared by the description and the schema of both time limits.
     */
    private static @NotNull String limits(int defaultSeconds, int maxSeconds) {
        return "(default " + defaultSeconds + ", at most " + maxSeconds + ")";
    }

    @Override
    public @NotNull String execute(@NotNull JsonObject args) throws InterruptedException {
        String prompt = text(args.get(PARAM_PROMPT));
        if (prompt == null) {
            return err("prompt is required and must not be blank");
        }
        int requested = intArg(args, PARAM_TIMEOUT, DEFAULT_TIMEOUT_SECONDS);
        String rejected = McpRequestDeadline.rejectNonPositive(requested);
        if (rejected != null) {
            return rejected;
        }
        int maxRuntime = intArg(args, PARAM_MAX_RUNTIME, DEFAULT_MAX_RUNTIME_SECONDS);
        if (maxRuntime <= 0) {
            return err(PARAM_MAX_RUNTIME + " must be a positive integer (seconds), got: " + maxRuntime);
        }
        String agentId = text(args.get(PARAM_AGENT));
        if (agentId == null) {
            agentId = ActiveAgentManager.getInstance(project).getActiveProfileId();
        }
        AbstractClient client = ClientRegistry.create(agentId, project);
        if (client == null) {
            return err("Agent '" + agentId + "' cannot run nested sessions (yet). Available: " + available());
        }
        if (!jobs.tryAcquire()) {
            return err("Another nested session is already running (see " + jobs.runningIds()
                + "). Wait for it with " + NestedSessionPolicy.READ_TOOL_ID + " or cancel it; a nested "
                + "session cannot start another one.");
        }
        NestedSessionJobs.Job job;
        try {
            job = start(client, prompt, args, Math.min(maxRuntime, MAX_RUNTIME_SECONDS));
        } catch (RuntimeException e) {
            jobs.release();
            throw e;
        }
        int wait = McpRequestDeadline.clamp(requested);
        String body;
        try {
            body = ReadNestedSessionTool.awaitReply(job, wait);
        } catch (InterruptedException e) {
            // The user cancelled this call. The agent never learns the session's id, so it could neither
            // read nor stop a session left running, and that session would block the next one.
            job.cancel();
            throw e;
        }
        return McpRequestDeadline.prependNotice(McpRequestDeadline.clampNotice(requested), body);
    }

    private @NotNull NestedSessionJobs.Job start(@NotNull AbstractClient client, @NotNull String prompt,
                                                 @NotNull JsonObject args, int runtimeSeconds) {
        client.setEphemeral(true);
        client.setNestedSessionKey(NestedSessionPolicy.newSessionKey());
        String description = text(args.get(PARAM_DESCRIPTION));
        if (description == null) {
            description = DEFAULT_DESCRIPTION;
        }
        NestedSessionChatView view = chatView(client, description, prompt);
        String sessionKey = client.getNestedSessionKey();
        NestedSessionRunner.Listener listener = withContextUsage(sessionKey, view);
        String cwd = project.getBasePath();
        NestedSessionRunner.Request request = new NestedSessionRunner.Request(
            prompt, cwd != null ? cwd : System.getProperty("user.home"), text(args.get(PARAM_MODEL)),
            runtimeSeconds);
        return jobs.start(client, request, listener, result -> {
            if (sessionKey != null) {
                ContextUsageService.getInstance(project).clearNested(sessionKey);
            }
            if (view != null) {
                view.finish(result);
            }
        });
    }

    /**
     * Wraps {@code view} so that the session's context figures also reach {@link ContextUsageService} under the
     * session's key, which is how {@code get_context_usage} called from inside the session finds them. The figures
     * are recorded whether or not a chat view exists; when one does, they also drive the gauge in its header.
     */
    private @NotNull NestedSessionRunner.Listener withContextUsage(@Nullable String sessionKey,
                                                                   @Nullable NestedSessionChatView view) {
        return new NestedSessionRunner.Listener() {
            @Override
            public void onText(@NotNull String text, @Nullable String messageId) {
                if (view != null) view.onText(text, messageId);
            }

            @Override
            public void onToolCall(@NotNull SessionUpdate.ToolCall call) {
                if (view != null) view.onToolCall(call);
            }

            @Override
            public void onToolCallUpdate(@NotNull SessionUpdate.ToolCallUpdate update) {
                if (view != null) view.onToolCallUpdate(update);
            }

            @Override
            public void onContextUsage(long used, long size) {
                if (sessionKey != null) {
                    ContextUsageService.getInstance(project).updateNested(sessionKey, used, size);
                }
                if (view != null) view.onContextUsage(used, size);
            }
        };
    }

    private @Nullable NestedSessionChatView chatView(@NotNull AbstractClient client,
                                                     @NotNull String description, @NotNull String prompt) {
        BroadcastChatPanel panel = BroadcastChatPanel.getInstance(project);
        if (panel == null) {
            return null;
        }
        NestedSessionChatView view = new NestedSessionChatView(panel);
        view.start(client.displayName(), description, prompt);
        return view;
    }

    private static int intArg(@NotNull JsonObject args, @NotNull String name, int fallback) {
        JsonElement element = args.get(name);
        return element != null && !element.isJsonNull() ? element.getAsInt() : fallback;
    }

    private static @NotNull String available() {
        return ClientRegistry.getAll().stream()
            .map(ClientRegistry.AgentDescriptor::id)
            .collect(Collectors.joining(", "));
    }

    private static @Nullable String text(@Nullable JsonElement element) {
        if (element == null || element.isJsonNull() || !element.isJsonPrimitive()) {
            return null;
        }
        String value = element.getAsString().trim();
        return value.isEmpty() ? null : value;
    }
}
