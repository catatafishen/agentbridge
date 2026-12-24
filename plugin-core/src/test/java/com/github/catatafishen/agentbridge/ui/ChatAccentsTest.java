package com.github.catatafishen.agentbridge.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Which accent the chat bubbles get from the saved colour keys.
 */
class ChatAccentsTest {

    private static final ChatTheme THEME = ChatTheme.INSTANCE;

    @Test
    void theAgentsOwnColourWinsOverTheProjectColourAndTheProfile() {
        ChatAccents.AgentAccent accent = ChatAccents.agent("PINK", "LIME", "copilot");
        assertSame(ThemeColor.PINK.getPair(), accent.getPair());
        assertEquals(-1, accent.getSlot());
    }

    @Test
    void theProjectColourWinsOverTheProfile() {
        ChatAccents.AgentAccent accent = ChatAccents.agent(null, "LIME", "copilot");
        assertSame(ThemeColor.LIME.getPair(), accent.getPair());
        assertEquals(-1, accent.getSlot());
    }

    @Test
    void anUnknownKeyCountsAsNoneAndTheProfileGivesItsPaletteSlot() {
        ChatAccents.AgentAccent accent = ChatAccents.agent("NOT_A_COLOUR", "", "junie");
        assertEquals(THEME.agentColorIndex("junie"), accent.getSlot());
        assertSame(THEME.getSA_PAIRS().get(accent.getSlot()), accent.getPair());
    }

    @Test
    void withoutAnyOfThemTheAgentGetsTheDefaultGreen() {
        ChatAccents.AgentAccent accent = ChatAccents.agent(null, null, "");
        assertSame(THEME.getAGENT_PAIR(), accent.getPair());
        assertEquals(-1, accent.getSlot());
    }

    @Test
    void theUserGetsThePickedColourOrTheDefault() {
        assertSame(ThemeColor.CORAL.getPair(), ChatAccents.user("CORAL"));
        assertSame(THEME.getUSER_PAIR(), ChatAccents.user(null));
        assertSame(THEME.getUSER_PAIR(), ChatAccents.user("nope"));
    }

    @Test
    void theSwingColourOfAPaletteSlotIsThePairsOwn() {
        // Sub-agent colouring compares SA_COLORS entries by identity.
        assertSame(THEME.getSA_PAIRS().get(2).getJb(), THEME.getSA_COLORS()[2]);
        assertSame(THEME.getUSER_PAIR().getJb(), THEME.getUSER_COLOR());
    }
}
