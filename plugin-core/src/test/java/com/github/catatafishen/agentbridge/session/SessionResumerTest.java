package com.github.catatafishen.agentbridge.session;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SessionResumerTest {

    @Test
    void theSessionTheChatAlreadyContinuesNeedsNoSwitch() {
        assertNull(SessionResumer.switchTarget("s1", "s1"));
    }

    @Test
    void anotherSessionIsSwitchedTo() {
        assertEquals("s2", SessionResumer.switchTarget("s2", "s1"));
    }

    @Test
    void withoutACurrentSessionTheChosenOneIsSwitchedTo() {
        assertEquals("s1", SessionResumer.switchTarget("s1", null));
    }
}
