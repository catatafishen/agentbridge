package com.github.catatafishen.agentbridge.psi;

import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;

/**
 * Decides how far a tool may bring forward the tool window that shows its result (the Terminal tab a
 * command was sent to, the Run tab of a command).
 *
 * <p>The chat prompt keeps the caret whenever it has focus: a tool window is then at most shown, never
 * activated, because activation moves keyboard focus into it. While the user is composing a prompt even
 * showing is skipped, so the layout does not shift under their typing.</p>
 */
public final class ToolWindowFollowPolicy {

    /**
     * What to do with the tool window.
     */
    public enum Action {
        /**
         * Leave the tool window as it is.
         */
        NONE,
        /**
         * Make the tool window visible and select the tab, without moving keyboard focus.
         */
        SHOW,
        /**
         * Make the tool window visible, select the tab and focus it.
         */
        ACTIVATE
    }

    private ToolWindowFollowPolicy() {
    }

    /**
     * @param allowed    whether the user lets this kind of tool window follow the agent at all
     * @param chatActive whether the AgentBridge chat tool window has focus
     * @param userTyping whether the user is composing a prompt in the chat right now
     */
    public static @NotNull Action decide(boolean allowed, boolean chatActive, boolean userTyping) {
        if (!allowed) return Action.NONE;
        if (!chatActive) return Action.ACTIVATE;
        return userTyping ? Action.NONE : Action.SHOW;
    }

    /**
     * {@link #decide} with the chat state read from {@code project}. Safe on any thread.
     */
    public static @NotNull Action decide(@NotNull Project project, boolean allowed) {
        if (!allowed) return Action.NONE;
        boolean chatActive = PsiBridgeService.isChatToolWindowActive(project);
        boolean typing = chatActive && PsiBridgeService.isUserTypingInChat(project);
        return decide(true, chatActive, typing);
    }
}
