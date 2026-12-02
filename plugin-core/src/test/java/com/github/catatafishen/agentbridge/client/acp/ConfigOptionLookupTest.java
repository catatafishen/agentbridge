package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.acp.protocol.NewSessionResponse;
import com.github.catatafishen.agentbridge.client.AbstractClient;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigOptionLookupTest {

    private static NewSessionResponse.SessionConfigOption session(String id, String category, String... values) {
        List<NewSessionResponse.SessionConfigOptionValue> vals = java.util.Arrays.stream(values)
            .map(v -> new NewSessionResponse.SessionConfigOptionValue(v, v))
            .toList();
        return new NewSessionResponse.SessionConfigOption(id, id, null, vals, null, category);
    }

    private static AbstractClient.AgentConfigOption agent(String id, String category, String... values) {
        List<AbstractClient.AgentConfigOptionValue> vals = java.util.Arrays.stream(values)
            .map(v -> new AbstractClient.AgentConfigOptionValue(v, v))
            .toList();
        return new AbstractClient.AgentConfigOption(id, id, null, vals, null, category);
    }

    @Test
    void categoryWinsOverAnIdThatLooksLikeIt() {
        var byId = session("mode", null, "a");
        var byCategory = session("agent_mode", "mode", "build", "plan");

        var found = ConfigOptionLookup.findSessionOption(List.of(byId, byCategory), ConfigOptionLookup.MODE);

        assertEquals("agent_mode", found.orElseThrow().id());
    }

    @Test
    void idIsTheFallbackWhenNoCategoryIsSent() {
        var found = ConfigOptionLookup.findSessionOption(
            List.of(session("effort", null, "low"), session("model", null, "m1")), ConfigOptionLookup.MODEL);

        assertEquals("model", found.orElseThrow().id());
    }

    @Test
    void optionWithAnotherCategoryIsNotTakenByItsId() {
        var found = ConfigOptionLookup.findSessionOption(
            List.of(session("mode", "_permissions", "ask", "auto")), ConfigOptionLookup.MODE);

        assertTrue(found.isEmpty());
    }

    @Test
    void optionsWithoutValuesAreSkipped() {
        var empty = session("first", "model");
        var withValues = session("second", "model", "m1");

        var found = ConfigOptionLookup.findSessionOption(List.of(empty, withValues), ConfigOptionLookup.MODEL);

        assertEquals("second", found.orElseThrow().id());
    }

    @Test
    void firstMatchInAgentOrderWins() {
        var found = ConfigOptionLookup.findAgentOption(
            List.of(agent("primary", "mode", "a"), agent("secondary", "mode", "b")), ConfigOptionLookup.MODE);

        assertEquals("primary", found.orElseThrow().id());
    }

    @Test
    void agentOptionsUseTheSameRules() {
        assertEquals("agent_mode", ConfigOptionLookup.findAgentOption(
            List.of(agent("mode", null, "x"), agent("agent_mode", "mode", "build")), ConfigOptionLookup.MODE)
            .orElseThrow().id());
        assertEquals("mode", ConfigOptionLookup.findAgentOption(
            List.of(agent("mode", null, "x")), ConfigOptionLookup.MODE).orElseThrow().id());
        assertTrue(ConfigOptionLookup.findAgentOption(List.of(), ConfigOptionLookup.MODE).isEmpty());
    }

    @Test
    void playsTheRoleByCategoryOrByIdWhenNoCategoryIsSent() {
        assertTrue(ConfigOptionLookup.plays(agent("effort", "thought_level", "low"), ConfigOptionLookup.THOUGHT_LEVEL));
        assertTrue(ConfigOptionLookup.plays(agent("thought_level", null, "low"), ConfigOptionLookup.THOUGHT_LEVEL));
        assertFalse(ConfigOptionLookup.plays(agent("thought_level", "mode", "low"), ConfigOptionLookup.THOUGHT_LEVEL));
        assertFalse(ConfigOptionLookup.plays(agent("effort", null, "low"), ConfigOptionLookup.THOUGHT_LEVEL));
    }
}
