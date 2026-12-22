package com.github.catatafishen.agentbridge.ui;

import com.github.catatafishen.agentbridge.custommcp.CustomMcpRegistrar;
import com.github.catatafishen.agentbridge.custommcp.CustomMcpSettings;
import com.github.catatafishen.agentbridge.custommcp.ToolListRefreshPolicy;
import com.github.catatafishen.agentbridge.psi.PlatformApiCompat;
import com.github.catatafishen.agentbridge.services.ActiveAgentManager;
import com.intellij.notification.Notification;
import com.intellij.notification.NotificationAction;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Switches a custom MCP server on or off for the current session, from the chat's session menu or
 * the side panel.
 *
 * <p>The server's tools are registered or removed in the background, which makes the MCP server
 * send {@code notifications/tools/list_changed}. For an agent not confirmed to act on that
 * notification ({@link ToolListRefreshPolicy}), the user is told the session may need a restart.</p>
 */
public final class CustomMcpSessionToggle {

    private static final Key<Notification> RESTART_NOTICE = Key.create("agentbridge.customMcp.restartNotice");

    private CustomMcpSessionToggle() {
    }

    /**
     * @param restartSession restarts the agent session keeping the conversation, offered as an
     *                       action on the notice; null where no restart is at hand
     */
    public static void apply(@NotNull Project project, @NotNull String serverId, boolean enabled,
                             @Nullable Runnable restartSession) {
        if (!CustomMcpSettings.getInstance(project).applyCurrentState(serverId, enabled)) return;
        CustomMcpRegistrar registrar = CustomMcpRegistrar.getInstance(project);
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            registrar.syncRegistrations();
            registrar.checkAllStatuses();
        });
        ActiveAgentManager agents = ActiveAgentManager.getInstance(project);
        if (ToolListRefreshPolicy.needsRestartNotice(agents.getActiveProfileId(), agents.isConnected())) {
            showRestartNotice(project, agents.getActiveProfile().getDisplayName(), restartSession);
        }
    }

    /**
     * Shows the notice, replacing an earlier one, so toggling several servers leaves one behind.
     */
    private static void showRestartNotice(@NotNull Project project, @NotNull String agentName,
                                          @Nullable Runnable restartSession) {
        Notification previous = project.getUserData(RESTART_NOTICE);
        if (previous != null) previous.expire();

        String howTo = restartSession != null ? "" : " Use Restart (Keep History) in the chat's session menu.";
        Notification notice = PlatformApiCompat.createNotification(
            "MCP tools changed",
            agentName + " may not see the change until its session is restarted." + howTo,
            NotificationType.INFORMATION);
        if (restartSession != null) {
            notice.addAction(NotificationAction.createSimpleExpiring("Restart (keep history)", restartSession));
        }
        project.putUserData(RESTART_NOTICE, notice);
        notice.notify(project);
    }
}
