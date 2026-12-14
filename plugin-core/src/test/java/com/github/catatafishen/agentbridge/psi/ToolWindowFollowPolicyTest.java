package com.github.catatafishen.agentbridge.psi;

import com.github.catatafishen.agentbridge.psi.ToolWindowFollowPolicy.Action;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests for {@link ToolWindowFollowPolicy#decide(boolean, boolean, boolean)}: how far a Terminal or Run
 * tab may come forward, without ever taking the caret from the chat prompt.
 */
class ToolWindowFollowPolicyTest {

    @Test
    @DisplayName("the tool window is activated when following is allowed and the chat does not have focus")
    void activatesWhenChatInactive() {
        assertEquals(Action.ACTIVATE, ToolWindowFollowPolicy.decide(true, false, false));
    }

    @Test
    @DisplayName("a focused but idle chat only shows the tool window, so the caret stays in the prompt")
    void focusedIdleChatOnlyShows() {
        assertEquals(Action.SHOW, ToolWindowFollowPolicy.decide(true, true, false));
    }

    @Test
    @DisplayName("typing in the chat leaves the tool window alone")
    void typingLeavesItAlone() {
        assertEquals(Action.NONE, ToolWindowFollowPolicy.decide(true, true, true));
    }

    @Test
    @DisplayName("following turned off wins over every chat state")
    void disallowedWinsOverChatState() {
        assertEquals(Action.NONE, ToolWindowFollowPolicy.decide(false, false, false));
        assertEquals(Action.NONE, ToolWindowFollowPolicy.decide(false, true, false));
        assertEquals(Action.NONE, ToolWindowFollowPolicy.decide(false, true, true));
    }

    @Test
    @DisplayName("a stale typing flag without chat focus still activates: typing only counts in a focused chat")
    void typingWithoutChatFocusActivates() {
        assertEquals(Action.ACTIVATE, ToolWindowFollowPolicy.decide(true, false, true));
    }
}
