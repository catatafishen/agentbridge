package com.github.catatafishen.agentbridge.client.claude;

import com.github.catatafishen.agentbridge.model.PlanUsage;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClaudeRateLimitParserTest {

    private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");

    @Test
    void everyUnifiedWindowIsKeptInTheCliOrder() {
        PlanUsage usage = parse("""
            {"type":"rate_limit_event","rate_limit_info":{"status":"allowed","resetsAt":1797858000,
             "rateLimitType":"five_hour","overageStatus":"rejected","isUsingOverage":false,
             "unifiedWindows":{"five_hour":{"utilization":0.37,"resetsAt":1797858000,"status":"allowed"},
                               "seven_day":{"utilization":0.36,"resetsAt":1798002000,"status":"allowed"}}}}""");

        assertNotNull(usage);
        assertEquals(List.of(
            new PlanUsage.Window("five_hour", 0.37, Instant.ofEpochSecond(1797858000), "allowed"),
            new PlanUsage.Window("seven_day", 0.36, Instant.ofEpochSecond(1798002000), "allowed")), usage.windows());
        assertEquals("allowed", usage.status());
        assertEquals("rejected", usage.overageStatus());
        assertFalse(usage.usingOverage());
        assertEquals(NOW, usage.receivedAt());
    }

    @Test
    void withoutUnifiedWindowsTheTopLevelFieldsDescribeTheNamedWindow() {
        PlanUsage usage = parse("""
            {"type":"rate_limit_event","rate_limit_info":{"status":"allowed_warning","rateLimitType":"seven_day",
             "resetsAt":1798002000,"utilization":0.91,"isUsingOverage":true}}""");

        assertNotNull(usage);
        assertEquals(List.of(new PlanUsage.Window("seven_day", 0.91, Instant.ofEpochSecond(1798002000),
            "allowed_warning")), usage.windows());
        assertTrue(usage.usingOverage());
        assertNull(usage.overageStatus());
    }

    @Test
    void anEmptyUnifiedWindowListFallsBackToTheTopLevelWindow() {
        PlanUsage usage = parse("""
            {"type":"rate_limit_event","rate_limit_info":{"rateLimitType":"five_hour","utilization":0.95,
             "unifiedWindows":{}}}""");

        assertNotNull(usage);
        assertEquals(List.of(new PlanUsage.Window("five_hour", 0.95, null, null)), usage.windows());
    }

    @Test
    void aWindowWithoutFiguresKeepsItsIdAndStatus() {
        PlanUsage usage = parse("""
            {"type":"rate_limit_event","rate_limit_info":{"unifiedWindows":{"five_hour":{"status":"rejected"}}}}""");

        assertNotNull(usage);
        PlanUsage.Window window = usage.windows().getFirst();
        assertEquals(new PlanUsage.Window("five_hour", null, null, "rejected"), window);
        assertTrue(window.isRejected());
    }

    @Test
    void aRefusedRequestThatNamesOnlyItsErrorIsNoUsage() {
        assertNull(parse("""
            {"type":"rate_limit_event","rate_limit_info":{"status":"rejected","errorCode":"credits_required"}}"""));
    }

    @Test
    void anEventWithoutInfoIsNoUsage() {
        assertNull(parse("""
            {"type":"rate_limit_event"}"""));
    }

    @Test
    void valuesOfTheWrongTypeAreLeftOut() {
        PlanUsage usage = parse("""
            {"type":"rate_limit_event","rate_limit_info":{"isUsingOverage":"yes",
             "unifiedWindows":{"five_hour":{"utilization":"high","resetsAt":null,"status":{}},"other":3}}}""");

        assertNotNull(usage);
        assertEquals(List.of(new PlanUsage.Window("five_hour", null, null, null)), usage.windows());
        assertFalse(usage.usingOverage());
    }

    private static PlanUsage parse(String json) {
        JsonObject event = JsonParser.parseString(json).getAsJsonObject();
        return ClaudeRateLimitParser.parse(event, NOW);
    }
}
