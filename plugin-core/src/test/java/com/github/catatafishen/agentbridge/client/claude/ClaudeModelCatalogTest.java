package com.github.catatafishen.agentbridge.client.claude;

import com.github.catatafishen.agentbridge.model.Model;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClaudeModelCatalogTest {

    private static BufferedReader reader(String text) {
        return new BufferedReader(new StringReader(text));
    }

    private static ClaudeCliTestFixtures.FakeProcess printing(String stdout, ByteArrayOutputStream stdin) {
        return new ClaudeCliTestFixtures.FakeProcess(
            new ByteArrayInputStream(stdout.getBytes(StandardCharsets.UTF_8)), stdin,
            new ByteArrayInputStream(new byte[0]));
    }

    private static ClaudeModelCatalog loaded() {
        ClaudeModelCatalog catalog = new ClaudeModelCatalog();
        assertNotNull(catalog.load(() -> printing(ClaudeCliTestFixtures.MODELS_RESPONSE, new ByteArrayOutputStream())));
        return catalog;
    }

    @Nested
    class Request {

        @Test
        void isAnInitializeControlRequestWithItsOwnId() {
            JsonObject request = JsonParser.parseString(ClaudeModelCatalog.initializeRequest()).getAsJsonObject();
            assertEquals("control_request", request.get("type").getAsString());
            assertEquals(ClaudeModelCatalog.REQUEST_ID, request.get("request_id").getAsString());
            assertEquals("initialize", request.getAsJsonObject("request").get("subtype").getAsString());
        }

        @Test
        void isWrittenToTheCliOnOneLine() {
            ByteArrayOutputStream stdin = new ByteArrayOutputStream();
            new ClaudeModelCatalog().load(() -> printing(ClaudeCliTestFixtures.MODELS_RESPONSE, stdin));
            assertEquals(ClaudeModelCatalog.initializeRequest() + "\n", stdin.toString(StandardCharsets.UTF_8));
        }
    }

    @Nested
    class Response {

        @Test
        void otherEventsAndAnswersToOtherRequestsAreSkipped() throws IOException {
            JsonObject payload = ClaudeModelCatalog.readResponse(reader("""
                not json
                {"type":"system","subtype":"init"}
                {"type":"control_response","response":{"subtype":"success","request_id":"other","response":{"models":[]}}}
                {"type":"control_response","response":{"subtype":"success","request_id":"agentbridge-models","response":{"pid":7}}}
                """));
            assertNotNull(payload);
            assertEquals(7, payload.get("pid").getAsInt());
        }

        @Test
        void aCliThatExitsWithoutAnAnswerGivesNone() throws IOException {
            assertNull(ClaudeModelCatalog.readResponse(reader("{\"type\":\"system\",\"subtype\":\"init\"}\n")));
        }

        @Test
        void anAnswerWithoutAPayloadIsEmpty() throws IOException {
            JsonObject payload = ClaudeModelCatalog.readResponse(reader("""
                {"type":"control_response","response":{"subtype":"success","request_id":"agentbridge-models"}}
                """));
            assertNotNull(payload);
            assertTrue(payload.isEmpty());
        }

        @Test
        void aRefusedRequestIsAnError() {
            BufferedReader stdout = reader("""
                {"type":"control_response","response":{"subtype":"error","request_id":"agentbridge-models","error":"Unsupported"}}
                """);
            IOException e = assertThrows(IOException.class, () -> ClaudeModelCatalog.readResponse(stdout));
            assertTrue(e.getMessage().contains("Unsupported"));
        }
    }

    @Nested
    class Parse {

        private final List<Model> models = loaded().load(() -> {
            throw new IOException("asked twice");
        });

        @Test
        void keepsTheCliOrderNamesAndDescriptions() {
            assertNotNull(models);
            assertEquals(List.of("default", "haiku", "claude-haiku-4-5-20251001", "claude-opus-4-6"),
                models.stream().map(Model::id).toList());
            assertEquals("Haiku 5.5", models.get(1).name());
            assertEquals("Fastest for quick answers", models.get(1).description());
        }

        @Test
        void keepsTheOverflowFlagForThePicker() {
            assertNotNull(models);
            assertTrue(models.get(2)._meta().get("overflow").getAsBoolean());
            assertNull(models.get(0)._meta().get("overflow"));
        }

        @Test
        void anEntryWithoutAValueIsSkippedAndOneWithoutANameUsesItsValue() {
            List<Model> parsed = ClaudeModelCatalog.parse(JsonParser.parseString("""
                {"models":[{"displayName":"No value"},{"value":"sonnet"}]}
                """).getAsJsonObject());
            assertEquals(1, parsed.size());
            assertEquals("sonnet", parsed.getFirst().name());
        }

        @Test
        void aResponseWithoutModelsGivesNone() {
            assertTrue(ClaudeModelCatalog.parse(new JsonObject()).isEmpty());
        }
    }

    @Nested
    class Load {

        @Test
        void theCliIsAskedOnce() {
            ClaudeModelCatalog catalog = new ClaudeModelCatalog();
            AtomicInteger runs = new AtomicInteger();
            ClaudeModelCatalog.Launcher launcher = () -> {
                runs.incrementAndGet();
                return printing(ClaudeCliTestFixtures.MODELS_RESPONSE, new ByteArrayOutputStream());
            };
            List<Model> first = catalog.load(launcher);
            assertSame(first, catalog.load(launcher));
            assertEquals(1, runs.get());
        }

        @Test
        void aFailedLoadIsKeptUntilCleared() {
            ClaudeModelCatalog catalog = new ClaudeModelCatalog();
            ClaudeModelCatalog.Launcher answering =
                () -> printing(ClaudeCliTestFixtures.MODELS_RESPONSE, new ByteArrayOutputStream());
            assertNull(catalog.load(() -> printing("", new ByteArrayOutputStream())));
            assertNull(catalog.load(answering));
            catalog.clear();
            assertNotNull(catalog.load(answering));
        }

        @Test
        void aCliThatCannotStartGivesNone() {
            assertNull(new ClaudeModelCatalog().load(() -> {
                throw new IOException("claude not found");
            }));
        }

        @Test
        void aLoadClearedWhileItRunsDoesNotKeepItsAnswer() {
            ClaudeModelCatalog catalog = new ClaudeModelCatalog();
            assertNotNull(catalog.load(() -> {
                catalog.clear();
                return printing(ClaudeCliTestFixtures.MODELS_RESPONSE, new ByteArrayOutputStream());
            }));
            assertNull(catalog.find("haiku"));
        }

        @Test
        void clearForgetsTheList() {
            ClaudeModelCatalog catalog = loaded();
            catalog.clear();
            assertNull(catalog.find("haiku"));
        }
    }

    @Nested
    class Find {

        private final ClaudeModelCatalog catalog = loaded();

        @Test
        void byAlias() {
            assertEquals("haiku", idOf(catalog.find("haiku")));
        }

        @Test
        void byAliasWithoutItsVariantSuffix() {
            assertEquals("default", idOf(catalog.find("default[1m]")));
        }

        @Test
        void byTheModelTheAliasResolvesTo() {
            assertEquals("haiku", idOf(catalog.find("claude-haiku-5-5")));
        }

        @Test
        void anUnknownOrMissingModelIsNotFound() {
            assertNull(catalog.find("gpt-5"));
            assertNull(catalog.find(null));
            assertNull(new ClaudeModelCatalog().find("haiku"));
        }

        private static String idOf(Model model) {
            assertNotNull(model);
            return model.id();
        }
    }

    @Nested
    class EffortLevels {

        private final ClaudeModelCatalog catalog = loaded();

        @Test
        void areTheModelsOwn() {
            assertEquals(List.of("low", "medium", "high", "max"),
                ClaudeModelCatalog.effortLevels(catalog.find("claude-opus-4-6")));
        }

        @Test
        void aModelTheCliListsWithoutLevelsTakesNone() {
            assertEquals(List.of(), ClaudeModelCatalog.effortLevels(catalog.find("claude-haiku-4-5-20251001")));
        }

        @Test
        void areUnknownForAModelTheCliDidNotDescribe() {
            assertNull(ClaudeModelCatalog.effortLevels(new Model("my-model", "my-model", null, null)));
        }
    }
}
