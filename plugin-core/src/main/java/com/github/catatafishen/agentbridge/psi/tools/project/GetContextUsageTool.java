package com.github.catatafishen.agentbridge.psi.tools.project;

import com.github.catatafishen.agentbridge.services.McpCallContext;
import com.github.catatafishen.agentbridge.session.ContextUsageService;
import com.google.gson.JsonObject;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;

import java.util.Locale;

/**
 * Reports how much of the agent's context window is used, from the figures the agent last reported.
 */
public final class GetContextUsageTool extends ProjectTool {

    public GetContextUsageTool(Project project) {
        super(project);
    }

    @Override
    public @NotNull String id() {
        return "get_context_usage";
    }

    @Override
    public @NotNull String displayName() {
        return "Get Context Usage";
    }

    @Override
    public @NotNull String description() {
        return "Report how much of your context window is used: used tokens, window size, free tokens and percent. " +
            "The figures are the ones the agent client last reported (the same as the title-bar gauge), so they " +
            "reflect the state after the last model step. Returns an error message when the client has reported " +
            "no context figures yet or does not report them. Takes no parameters.";
    }

    @Override
    public @NotNull Kind kind() {
        return Kind.READ;
    }

    @Override
    public boolean isReadOnly() {
        return true;
    }

    @Override
    public @NotNull String execute(@NotNull JsonObject args) {
        var usage = ContextUsageService.getInstance(project).forSession(McpCallContext.current());
        if (usage == null) {
            return "Error: No context usage has been reported yet in this session. The agent client may not " +
                "report it; try again after the next model step.";
        }
        return String.format(Locale.ROOT,
            "Context used: %d tokens of %d (%.1f%%). Free: %d tokens.",
            usage.used(), usage.size(), usage.percent(), Math.max(0, usage.size() - usage.used()));
    }
}
