package com.github.catatafishen.agentbridge.client.claude;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ClaudeContextGaugeTest {

    private static final String MODEL = "claude-main";
    private static final String RESULT_WITH_WINDOW = """
        {"type":"result","modelUsage":{"claude-main":{"contextWindow":200000}}}""";

    private final ClaudeContextGauge gauge = new ClaudeContextGauge();

    @Test
    void theContextIsThePromptPlusTheAnswerOfTheLastRequest() {
        ClaudeContextGauge.Run run = gauge.startRun();
        run.onAssistantMessage(message(MODEL, 10, 1000, 0, 50));
        run.onAssistantMessage(message(MODEL, 5, 200, 1100, 30));

        ClaudeContextGauge.Reading reading = run.onResult(json(RESULT_WITH_WINDOW));

        assertEquals(new ClaudeContextGauge.Reading(5 + 200 + 1100 + 30, 200_000), reading);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        another model's window is not used | {"claude-helper":{"contextWindow":1000000},"claude-main":{"contextWindow":200000}} | 200000
        a key with a variant suffix        | {"claude-main[1m]":{"contextWindow":1000000}}                                         | 1000000
        a canonical name                   | {"main-alias":{"contextWindow":300000,"canonicalModel":"claude-main"}}               | 300000
        """)
    void theWindowIsTheOneOfTheModelThatWroteTheMessages(String matchedBy, String modelUsage, long window) {
        ClaudeContextGauge.Run run = gauge.startRun();
        run.onAssistantMessage(message(MODEL, 1, 0, 0, 1));

        ClaudeContextGauge.Reading reading = run.onResult(json("{\"modelUsage\":" + modelUsage + "}"));

        assertEquals(window, reading.size(), matchedBy);
    }

    @Test
    void aSyntheticMessageDoesNotReplaceTheLastRequestsContext() {
        ClaudeContextGauge.Run run = gauge.startRun();
        run.onAssistantMessage(message(MODEL, 5, 200, 1100, 30));
        run.onAssistantMessage(message("<synthetic>", 0, 0, 0, 0));
        run.onAssistantMessage(message(MODEL, 0, 0, 0, 0));

        assertEquals(new ClaudeContextGauge.Reading(1335, 200_000), run.onResult(json(RESULT_WITH_WINDOW)));
    }

    @Test
    void aResultWithoutTheModelsWindowLeavesTheGaugeAlone() {
        ClaudeContextGauge.Run run = gauge.startRun();
        run.onAssistantMessage(message(MODEL, 1, 0, 0, 1));

        assertNull(run.onResult(json("""
            {"modelUsage":{"claude-helper":{"contextWindow":1000000}}}""")));
        assertNull(gauge.startRun().onResult(json("{}")));
    }

    @Test
    void aZeroWindowIsNotAWindow() {
        ClaudeContextGauge.Run run = gauge.startRun();
        run.onAssistantMessage(message(MODEL, 1, 0, 0, 1));

        assertNull(run.onResult(json("""
            {"modelUsage":{"claude-main":{"contextWindow":0}}}""")));
    }

    @Test
    void aRunWithoutAnAssistantUsageHasNoReading() {
        ClaudeContextGauge.Run run = gauge.startRun();
        run.onAssistantMessage(json("""
            {"model":"claude-main","content":[]}"""));

        assertNull(run.onResult(json(RESULT_WITH_WINDOW)));
    }

    @Test
    void theResultsLastIterationReplacesTheStreamingOutputCount() {
        ClaudeContextGauge.Run run = gauge.startRun();
        run.onAssistantMessage(message(MODEL, 2, 172, 38542, 8));

        ClaudeContextGauge.Reading reading = run.onResult(json("""
            {"usage":{"output_tokens":814,"iterations":[{"input_tokens":2,"cache_creation_input_tokens":172,\
            "cache_read_input_tokens":38542,"output_tokens":393,"type":"message"}]},\
            "modelUsage":{"claude-main":{"contextWindow":200000}}}"""));

        assertEquals(new ClaudeContextGauge.Reading(2 + 172 + 38542 + 393, 200_000), reading);
    }

    @Test
    void theLastIterationOfTypeMessageIsUsed() {
        ClaudeContextGauge.Run run = gauge.startRun();
        run.onAssistantMessage(message(MODEL, 1, 0, 0, 1));

        ClaudeContextGauge.Reading reading = run.onResult(json("""
            {"usage":{"iterations":[{"input_tokens":100,"output_tokens":10,"type":"message"},\
            {"input_tokens":300,"output_tokens":30,"type":"message"},{"input_tokens":9999,"type":"other"}]},\
            "modelUsage":{"claude-main":{"contextWindow":200000}}}"""));

        assertEquals(330, reading.used());
    }

    @Test
    void aResultWithoutIterationsKeepsTheAssistantMessagesCount() {
        ClaudeContextGauge.Run run = gauge.startRun();
        run.onAssistantMessage(message(MODEL, 2, 100, 200, 8));

        assertEquals(310, run.onResult(json(RESULT_WITH_WINDOW)).used());
    }

    @Test
    void iterationsWithoutAMainAgentMessageGiveNoReading() {
        ClaudeContextGauge.Run run = gauge.startRun();

        assertNull(run.onResult(json("""
            {"usage":{"iterations":[{"input_tokens":300,"output_tokens":30,"type":"message"}]},\
            "modelUsage":{"claude-main":{"contextWindow":200000}}}""")));
    }

    @Test
    void theGaugeMovesDuringATurnOnceAnEarlierTurnNamedTheWindow() {
        ClaudeContextGauge.Run first = gauge.startRun();
        assertNull(first.onAssistantMessage(message(MODEL, 1, 100, 0, 10)), "no window known yet");
        first.onResult(json(RESULT_WITH_WINDOW));

        ClaudeContextGauge.Run second = gauge.startRun();
        assertEquals(new ClaudeContextGauge.Reading(500, 200_000),
            second.onAssistantMessage(message(MODEL, 0, 0, 450, 50)));
    }

    @Test
    void aMessageSplitIntoSeveralEventsReportsOnce() {
        gauge.startRun().onResult(json(RESULT_WITH_WINDOW));
        ClaudeContextGauge.Run run = gauge.startRun();

        JsonObject block = message(MODEL, 0, 0, 450, 50);
        assertEquals(500, run.onAssistantMessage(block).used());
        assertNull(run.onAssistantMessage(block), "the same usage again");
    }

    private static JsonObject message(@NotNull String model, long input, long cacheCreation, long cacheRead,
                                      long output) {
        return json("""
            {"model":"%s","content":[],"usage":{"input_tokens":%d,"cache_creation_input_tokens":%d,\
            "cache_read_input_tokens":%d,"output_tokens":%d}}""".formatted(model, input, cacheCreation, cacheRead, output));
    }

    private static JsonObject json(@NotNull String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }
}
