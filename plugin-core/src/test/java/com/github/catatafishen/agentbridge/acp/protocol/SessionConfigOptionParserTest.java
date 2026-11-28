package com.github.catatafishen.agentbridge.acp.protocol;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionConfigOptionParserTest {

    private static NewSessionResponse.SessionConfigOption parse(String json) {
        return SessionConfigOptionParser.parse(JsonParser.parseString(json).getAsJsonObject());
    }

    private static List<String> valueIds(NewSessionResponse.SessionConfigOption option) {
        return option.values().stream().map(NewSessionResponse.SessionConfigOptionValue::id).toList();
    }

    @Test
    void specShapeIsReadWithCategory() {
        var option = parse("""
            {"id": "agent_mode", "name": "Session Mode", "description": "How the agent works",
             "category": "mode", "type": "select", "currentValue": "plan",
             "options": [{"value": "build", "name": "Build"}, {"value": "plan", "name": "Plan"}]}""");

        assertEquals("agent_mode", option.id());
        assertEquals("Session Mode", option.label());
        assertEquals("How the agent works", option.description());
        assertEquals("mode", option.category());
        assertEquals("plan", option.selectedValueId());
        assertEquals(List.of("build", "plan"), valueIds(option));
        assertEquals("Plan", option.values().get(1).label());
    }

    @Test
    void missingCategoryIsNull() {
        var option = parse("""
            {"id": "effort", "name": "Effort", "currentValue": "low",
             "options": [{"value": "low"}]}""");

        assertNull(option.category());
        assertEquals("low", option.values().getFirst().label(), "a value without a name is labelled by its id");
    }

    @Test
    void groupedOptionsAreFlattenedInOrder() {
        var option = parse("""
            {"id": "model", "name": "Model", "category": "model", "currentValue": "b2",
             "options": [
               {"group": "fast", "name": "Fast", "options": [{"value": "a1", "name": "A1"}, {"value": "a2", "name": "A2"}]},
               {"group": "smart", "name": "Smart", "options": [{"value": "b1", "name": "B1"}, {"value": "b2", "name": "B2"}],
                "_meta": {"x": 1}}
             ]}""");

        assertEquals(List.of("a1", "a2", "b1", "b2"), valueIds(option));
        assertEquals("B2", option.values().get(3).label());
    }

    @Test
    void groupWithoutNestedOptionsIsSkipped() {
        var option = parse("""
            {"id": "model",
             "options": [{"group": "empty", "name": "Empty"}, {"value": "m1", "name": "M1"}]}""");

        assertEquals(List.of("m1"), valueIds(option), "an entry with no value and no options offers nothing");
    }

    @Test
    void legacyShapeStillWins() {
        var option = parse("""
            {"id": "effort", "label": "Effort", "name": "Ignored", "selectedValueId": "hi", "currentValue": "lo",
             "values": [{"id": "hi", "label": "High"}], "options": [{"value": "lo"}]}""");

        assertEquals("Effort", option.label());
        assertEquals("hi", option.selectedValueId());
        assertEquals(List.of("hi"), valueIds(option), "values takes priority over options");
    }

    @Test
    void nonObjectsAndNullsAreIgnored() {
        var options = SessionConfigOptionParser.parseAll(JsonParser.parseString("""
            [42, null,
             {"id": "x", "category": null, "options": ["bad", {"value": "v"}]}]""").getAsJsonArray());

        assertEquals(1, options.size());
        assertNull(options.getFirst().category());
        assertEquals(List.of("v"), valueIds(options.getFirst()));
    }

    @Test
    void optionWithoutValuesHasEmptyList() {
        var option = parse("""
            {"id": "flag", "name": "Flag",
             "type": "boolean", "currentValue": true}""");

        assertTrue(option.values().isEmpty());
        assertEquals("true", option.selectedValueId());
    }
}
