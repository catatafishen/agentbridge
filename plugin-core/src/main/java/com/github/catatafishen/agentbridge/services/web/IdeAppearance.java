package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.client.acp.AcpClient;
import com.github.catatafishen.agentbridge.services.ActiveAgentManager;
import com.github.catatafishen.agentbridge.services.AgentProfile;
import com.github.catatafishen.agentbridge.settings.McpServerSettings;
import com.github.catatafishen.agentbridge.ui.ChatAccents;
import com.github.catatafishen.agentbridge.ui.ChatTheme;
import com.github.catatafishen.agentbridge.ui.ColorPair;
import com.github.catatafishen.agentbridge.ui.ToolKindColors;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The palette {@link WebAppearanceRoutes} serves: the project's chat colour settings, resolved the
 * way the IDE's chat panel resolves them for the active agent.
 */
public record IdeAppearance(@NotNull Project project) implements Supplier<Map<String, ColorPair>> {

    @Override
    public Map<String, ColorPair> get() {
        McpServerSettings settings = McpServerSettings.getInstance(project);
        AgentProfile profile = ActiveAgentManager.getInstance(project).getActiveProfile();
        String clientType = profile.getClientCssClass();
        String clientKey = clientType.isEmpty() ? null : AcpClient.loadAgentBubbleColorKey(clientType);

        Map<String, ColorPair> palette = new LinkedHashMap<>();
        palette.put("user", ChatAccents.user(settings.getUserBubbleColorKey()));
        palette.put("agent", ChatAccents.agent(clientKey, settings.getAgentBubbleColorKey(), profile.getId()).getPair());
        palette.put("read", ToolKindColors.readTheme(settings).getPair());
        palette.put("search", ToolKindColors.searchTheme(settings).getPair());
        palette.put("edit", ToolKindColors.editTheme(settings).getPair());
        palette.put("execute", ToolKindColors.executeTheme(settings).getPair());
        palette.put("other", ChatTheme.INSTANCE.getTHINK_PAIR());
        return palette;
    }
}
