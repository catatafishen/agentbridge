package com.github.catatafishen.agentbridge.client.acp;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@DisplayName("OpenCodePromptError")
class OpenCodePromptErrorTest {

    private static final Instant NOW = Instant.parse("2026-11-26T14:31:00Z");
    private static final ZoneId UTC = ZoneOffset.UTC;

    private static String describe(String message, String dataJson) {
        JsonElement data = dataJson == null ? null : JsonParser.parseString(dataJson);
        return OpenCodePromptError.describe(message, data, NOW, UTC);
    }

    @Nested
    @DisplayName("describe")
    class Describe {

        @Test
        @DisplayName("rate limit names the HTTP status and when to try again")
        void rateLimitNamesStatusAndRetryTime() {
            assertEquals("Rate limit reached (HTTP 429). Try again in about 1 min (14:32).",
                describe("Internal error: Rate limit reached",
                    "{\"service\":\"session\",\"errorName\":\"provider.rate-limit\",\"status\":429,\"retryAfterMs\":60000}"));
        }

        @Test
        @DisplayName("an error without retryAfterMs names only the status")
        void statusWithoutRetry() {
            assertEquals("Provider unavailable (HTTP 503)",
                describe("Internal error: Provider unavailable",
                    "{\"service\":\"session\",\"errorName\":\"provider.unavailable\",\"status\":503}"));
        }

        @Test
        @DisplayName("a command error drops the raw data")
        void commandErrorDropsRawData() {
            assertEquals("Usage: /review <target>",
                describe("Internal error: Usage: /review <target>",
                    "{\"service\":\"command\",\"errorName\":\"CommandExecutionError\"}"));
        }

        @Test
        @DisplayName("a message ending in a full stop gets no second one")
        void messageEndingInFullStop() {
            assertEquals("Free usage limit reached. Try again in about 3 h (17:31).",
                describe("Free usage limit reached.",
                    "{\"errorName\":\"provider.free-limit\",\"retryAfterMs\":10800000}"));
        }

        @Test
        @DisplayName("the status goes before the full stop of a message that ends a sentence")
        void statusBeforeFullStop() {
            assertEquals("Free usage limit reached. Connect a provider or switch models (HTTP 429). "
                    + "Try again in about 3 h 42 min (18:13).",
                describe("Internal error: Free usage limit reached. Connect a provider or switch models.",
                    "{\"service\":\"session\",\"errorName\":\"provider.free-limit\",\"status\":429,\"retryAfterMs\":13275000}"));
        }

        @Test
        @DisplayName("a sentence with a status and no retry keeps its full stop")
        void sentenceWithStatusWithoutRetry() {
            assertEquals("Workspace usage limit reached (HTTP 429).",
                describe("Workspace usage limit reached.",
                    "{\"errorName\":\"provider.budget-limit\",\"status\":429}"));
        }

        @Test
        @DisplayName("an empty message with a status starts with the status")
        void emptyMessageWithStatus() {
            assertEquals("HTTP 429. Try again in about 5 s.",
                describe("", "{\"errorName\":\"x\",\"status\":429,\"retryAfterMs\":5000}"));
        }

        @Test
        @DisplayName("a wait beyond 45 days is ignored")
        void implausibleWaitIgnored() {
            assertEquals("Busy.", describe("Busy.", "{\"errorName\":\"x\",\"retryAfterMs\":1e30}"));
        }

        @Test
        @DisplayName("an error that says nothing falls back to the default message")
        void nothingToSay() {
            assertNull(describe("", "{\"errorName\":\"x\"}"));
        }

        @Test
        @DisplayName("an empty message is only the retry hint")
        void emptyMessage() {
            assertEquals("Try again in about 5 s.", describe("", "{\"errorName\":\"x\",\"retryAfterMs\":5000}"));
        }

        @Test
        @DisplayName("a bare Internal error prefix is kept")
        void bareInternalErrorPrefixIsKept() {
            assertEquals("Internal error: ", describe("Internal error: ", "{\"errorName\":\"x\"}"));
        }

        @Test
        @DisplayName("non-numeric status and zero retryAfterMs are ignored")
        void nonNumericStatusAndZeroRetryIgnored() {
            assertEquals("Busy", describe("Busy", "{\"errorName\":\"x\",\"status\":\"429\",\"retryAfterMs\":0}"));
        }

        @Test
        @DisplayName("data without errorName is not OpenCode's shape")
        void dataWithoutErrorName() {
            assertNull(describe("Internal error", "{\"details\":\"stack\"}"));
        }

        @Test
        @DisplayName("missing or non-object data is not OpenCode's shape")
        void missingOrNonObjectData() {
            assertNull(describe("Internal error", null));
            assertNull(OpenCodePromptError.describe("Internal error", new JsonPrimitive("text"), NOW, UTC));
            assertNull(describe("Internal error", "[1,2]"));
        }
    }

    @Nested
    @DisplayName("retryHint")
    class RetryHint {

        private static String hint(long millis) {
            return OpenCodePromptError.retryHint(Duration.ofMillis(millis), NOW, UTC);
        }

        @Test
        @DisplayName("under a minute is in seconds, rounded up")
        void underAMinuteInSeconds() {
            assertEquals("in about 2 s", hint(1_500));
            assertEquals("in about 59 s", hint(59_000));
        }

        @Test
        @DisplayName("a minute or more is in minutes, rounded up, with the clock time")
        void minutesRoundedUp() {
            assertEquals("in about 1 min (14:32)", hint(60_000));
            assertEquals("in about 2 min (14:33)", hint(61_000));
            assertEquals("in about 59 min (15:30)", hint(59 * 60_000L));
        }

        @Test
        @DisplayName("the clock time is rounded up to the next minute")
        void clockTimeRoundedUp() {
            Instant halfPast = Instant.parse("2026-11-26T14:31:30Z");
            assertEquals("in about 2 min (14:33)",
                OpenCodePromptError.retryHint(Duration.ofMillis(61_000), halfPast, UTC));
            assertEquals("in about 2 min (14:33)",
                OpenCodePromptError.retryHint(Duration.ofSeconds(90), halfPast, UTC));
        }

        @Test
        @DisplayName("an hour or more is in hours and minutes")
        void hoursAndMinutes() {
            assertEquals("in about 1 h (15:31)", hint(60 * 60_000L));
            assertEquals("in about 1 h 30 min (16:01)", hint(90 * 60_000L));
        }

        @Test
        @DisplayName("a retry time on another day names the date")
        void anotherDayNamesTheDate() {
            assertEquals("in about 10 h 29 min (Nov 27, 01:00)", hint((10 * 60 + 29) * 60_000L));
        }

        @Test
        @DisplayName("the clock time is in the given zone")
        void clockTimeInZone() {
            assertEquals("in about 1 min (15:32)",
                OpenCodePromptError.retryHint(Duration.ofMinutes(1), NOW, ZoneId.of("Europe/Bratislava")));
        }
    }

    @Nested
    @DisplayName("retryAfter")
    class RetryAfter {

        private Duration retryAfter(String dataJson) {
            return OpenCodePromptError.retryAfter(dataJson == null ? null : JsonParser.parseString(dataJson));
        }

        @Test
        @DisplayName("retryAfterMs is the wait")
        void retryAfterMsIsTheWait() {
            assertEquals(Duration.ofMillis(13_275_000),
                retryAfter("{\"errorName\":\"provider.free-limit\",\"status\":429,\"retryAfterMs\":13275000}"));
        }

        @Test
        @DisplayName("no retryAfterMs, no data or data that is not an object give no wait")
        void missingWait() {
            assertNull(retryAfter("{\"errorName\":\"provider.error\",\"status\":500}"));
            assertNull(retryAfter(null));
            assertNull(retryAfter("[1,2]"));
        }

        @Test
        @DisplayName("a zero, negative or text wait gives no wait")
        void implausibleWait() {
            assertNull(retryAfter("{\"retryAfterMs\":0}"));
            assertNull(retryAfter("{\"retryAfterMs\":-5}"));
            assertNull(retryAfter("{\"retryAfterMs\":\"soon\"}"));
        }

        @Test
        @DisplayName("a wait over 45 days is ignored")
        void tooLongWait() {
            assertNull(retryAfter("{\"retryAfterMs\":" + Duration.ofDays(46).toMillis() + "}"));
            assertEquals(Duration.ofDays(45), retryAfter("{\"retryAfterMs\":" + Duration.ofDays(45).toMillis() + "}"));
        }
    }

    @Nested
    @DisplayName("limitResetAfter")
    class LimitResetAfter {

        private Duration limitResetAfter(String dataJson) {
            return OpenCodePromptError.limitResetAfter(JsonParser.parseString(dataJson));
        }

        @Test
        @DisplayName("a rate or usage limit (HTTP 429) gives its wait")
        void aLimitGivesItsWait() {
            assertEquals(Duration.ofMinutes(5),
                limitResetAfter("{\"errorName\":\"provider.go-limit\",\"status\":429,\"retryAfterMs\":300000}"));
        }

        @Test
        @DisplayName("a transient provider error with a wait is no limit")
        void aTransientErrorIsNoLimit() {
            assertNull(limitResetAfter("{\"errorName\":\"provider.internal\",\"status\":503,\"retryAfterMs\":2000}"));
        }

        @Test
        @DisplayName("data without errorName or status is not OpenCode's limit error")
        void notOpenCodesShape() {
            assertNull(limitResetAfter("{\"status\":429,\"retryAfterMs\":300000}"));
            assertNull(limitResetAfter("{\"errorName\":\"provider.rate-limit\",\"retryAfterMs\":300000}"));
        }

        @Test
        @DisplayName("a limit without a plausible wait gives none")
        void aLimitWithoutWait() {
            assertNull(limitResetAfter("{\"errorName\":\"provider.budget-limit\",\"status\":429}"));
        }
    }
}
