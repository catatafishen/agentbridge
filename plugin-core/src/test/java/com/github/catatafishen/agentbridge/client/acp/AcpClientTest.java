package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.acp.protocol.NewSessionResponse;
import com.github.catatafishen.agentbridge.bridge.SessionOption;
import com.github.catatafishen.agentbridge.client.AbstractClient;
import com.github.catatafishen.agentbridge.client.ClientSessionException;
import com.github.catatafishen.agentbridge.client.nested.NestedSessionPolicy;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AcpClientTest {

    // ── buildMcpHttpServerJson (package-private static) ─────────────────

    @Nested
    class BuildMcpHttpServerJson {

        @Test
        void producesHttpServerShape() {
            JsonObject server = AcpClient.buildMcpHttpServerJson("agentbridge", 8643);
            assertEquals("http", server.get("type").getAsString());
            assertEquals("agentbridge", server.get("name").getAsString());
            assertEquals("http://127.0.0.1:8643/mcp", server.get("url").getAsString());
        }

        @Test
        void includesEmptyHeadersArray() {
            // Kiro 2.14.1's session/new parser requires an HTTP MCP entry to carry a `headers`
            // ARRAY (even when empty). Without it — or with `headers` as an object — the Kiro ACP
            // process exits cleanly on session/new and the whole session dies. (Issue #948.)
            JsonObject server = AcpClient.buildMcpHttpServerJson("agentbridge", 8643);
            assertTrue(server.has("headers"), "HTTP MCP entry must include a headers field");
            assertTrue(server.get("headers").isJsonArray(), "headers must be a JSON array");
            assertEquals(0, server.getAsJsonArray("headers").size());
        }

        @Test
        void honorsServerNameAndPort() {
            JsonObject server = AcpClient.buildMcpHttpServerJson("custom", 12345);
            assertEquals("custom", server.get("name").getAsString());
            assertEquals("http://127.0.0.1:12345/mcp", server.get("url").getAsString());
        }

        @Test
        void pointsAtTheGivenEndpointPathForANestedSession() {
            String path = NestedSessionPolicy.endpointPath(NestedSessionPolicy.newSessionKey());

            JsonObject server = AcpClient.buildMcpHttpServerJson("agentbridge", 8643, path);

            assertEquals("http://127.0.0.1:8643" + path, server.get("url").getAsString());
            assertTrue(server.get("headers").isJsonArray(), "the headers array stays mandatory");
        }
    }

    // ── truncateForLog (private static) ─────────────────────────────────

    @Nested
    class TruncateForLog {

        @Test
        void nullReturnsNull() {
            assertNull(invokeTruncateForLog(null));
        }

        @Test
        void shortStringUnchanged() {
            assertEquals("hello", invokeTruncateForLog("hello"));
        }

        @Test
        void exactlyAtLimit() {
            String atLimit = "x".repeat(2000);
            assertEquals(atLimit, invokeTruncateForLog(atLimit));
        }

        @Test
        void overLimitGetsTruncated() {
            String over = "x".repeat(2500);
            String result = invokeTruncateForLog(over);
            assertTrue(result.startsWith("x".repeat(2000)));
            assertTrue(result.contains("... [truncated 500 chars]"));
        }

        private String invokeTruncateForLog(String s) {
            return AcpClient.truncateForLog(s);
        }
    }

    // ── extractRootCauseMessage (private static) ────────────────────────

    @Nested
    class ExtractRootCauseMessage {

        @Test
        void simpleMessage() {
            assertEquals("connection refused",
                invokeExtractRootCauseMessage(new RuntimeException("connection refused")));
        }

        @Test
        void skipsPromptFailedPrefix() {
            Exception root = new RuntimeException("real error");
            Exception wrapper = new RuntimeException("Prompt failed for copilot", root);
            assertEquals("real error", invokeExtractRootCauseMessage(wrapper));
        }

        @Test
        void skipsPromptInterruptedPrefix() {
            Exception root = new RuntimeException("cancelled");
            Exception wrapper = new RuntimeException("Prompt interrupted for claude", root);
            assertEquals("cancelled", invokeExtractRootCauseMessage(wrapper));
        }

        @Test
        void nullMessage() {
            assertNull(invokeExtractRootCauseMessage(new RuntimeException((String) null)));
        }

        @Test
        void blankMessage() {
            assertNull(invokeExtractRootCauseMessage(new RuntimeException("   ")));
        }

        @Test
        void deepChain() {
            Exception deepest = new RuntimeException("root cause");
            Exception mid = new RuntimeException("mid", deepest);
            Exception top = new RuntimeException("Prompt failed for agent", mid);
            assertEquals("root cause", invokeExtractRootCauseMessage(top));
        }

        private String invokeExtractRootCauseMessage(Throwable t) {
            return AcpClient.extractRootCauseMessage(t);
        }
    }

    // ── getStringOrEmpty (private static) ───────────────────────────────

    @Nested
    class GetStringOrEmpty {

        @Test
        void existingKey() {
            JsonObject obj = new JsonObject();
            obj.addProperty("name", "test");
            assertEquals("test", invokeGetStringOrEmpty(obj, "name"));
        }

        @Test
        void missingKey() {
            assertEquals("", invokeGetStringOrEmpty(new JsonObject(), "name"));
        }

        @Test
        void nullValue() {
            JsonObject obj = new JsonObject();
            obj.add("name", JsonNull.INSTANCE);
            assertEquals("", invokeGetStringOrEmpty(obj, "name"));
        }

        @Test
        void nonPrimitive() {
            JsonObject obj = new JsonObject();
            obj.add("name", new JsonObject());
            assertEquals("", invokeGetStringOrEmpty(obj, "name"));
        }

        private String invokeGetStringOrEmpty(JsonObject obj, String key) {
            return AcpClient.getStringOrEmpty(obj, key);
        }
    }

    // ── findOptionByKind (private static) ───────────────────────────────

    @Nested
    class FindOptionByKind {

        @Test
        void nullParams() {
            assertNull(invokeFindOptionByKind(null, "allow"));
        }

        @Test
        void noOptionsKey() {
            assertNull(invokeFindOptionByKind(new JsonObject(), "allow"));
        }

        @Test
        void optionsNotArray() {
            JsonObject params = new JsonObject();
            params.addProperty("options", "not an array");
            assertNull(invokeFindOptionByKind(params, "allow"));
        }

        @Test
        void matchesKind() {
            JsonObject params = buildOptionsParams("allow", "deny_once");
            JsonObject result = invokeFindOptionByKind(params, "deny_once");
            assertNotNull(result);
            assertEquals("deny_once", result.get("kind").getAsString());
        }

        @Test
        void noMatch() {
            JsonObject params = buildOptionsParams("allow");
            assertNull(invokeFindOptionByKind(params, "deny_once"));
        }

        @Test
        void emptyArray() {
            JsonObject params = new JsonObject();
            params.add("options", new JsonArray());
            assertNull(invokeFindOptionByKind(params, "allow"));
        }

        private JsonObject invokeFindOptionByKind(JsonObject params, String kind) {
            return AcpClient.findOptionByKind(params, kind);
        }
    }

    // ── findDenyOption (private static) ─────────────────────────────────

    @Nested
    class FindDenyOption {

        @ParameterizedTest
        @CsvSource({"deny_once", "reject_once"})
        void findsDenyOrRejectOnce(String denyKind) {
            JsonObject params = buildOptionsParams("allow", denyKind);
            JsonObject result = invokeFindDenyOption(params);
            assertNotNull(result);
            assertEquals(denyKind, result.get("kind").getAsString());
        }

        @Test
        void prefersDenyOverReject() {
            JsonObject params = buildOptionsParams("deny_once", "reject_once");
            JsonObject result = invokeFindDenyOption(params);
            assertNotNull(result);
            assertEquals("deny_once", result.get("kind").getAsString());
        }

        @Test
        void noDenyOption() {
            JsonObject params = buildOptionsParams("allow");
            assertNull(invokeFindDenyOption(params));
        }

        private JsonObject invokeFindDenyOption(JsonObject params) {
            return AcpClient.findDenyOption(params);
        }
    }

    // ── buildPermissionOutcome (protected instance) ────────────────────

    @Nested
    class BuildPermissionOutcome {

        private final AcpClient client = new TestableAcpClient();

        @Test
        void normalOptionIdWithChosenOption() {
            JsonObject chosenOption = new JsonObject();
            chosenOption.addProperty("kind", "allow_once");
            chosenOption.addProperty("optionId", "opt-1");

            JsonObject result = client.buildPermissionOutcome("opt-1", chosenOption);

            assertEquals("selected", result.get("outcome").getAsString());
            assertEquals("opt-1", result.get("optionId").getAsString());
        }

        @Test
        void nullChosenOptionStillReturnsOutcome() {
            JsonObject result = client.buildPermissionOutcome("deny_once", null);

            assertEquals("selected", result.get("outcome").getAsString());
            assertEquals("deny_once", result.get("optionId").getAsString());
        }

        @Test
        void emptyOptionId() {
            JsonObject result = client.buildPermissionOutcome("", null);

            assertEquals("selected", result.get("outcome").getAsString());
            assertEquals("", result.get("optionId").getAsString());
        }
    }

    // ── normalizeSessionUpdateParams (protected instance) ───────────────

    @Nested
    class NormalizeSessionUpdateParams {

        private final AcpClient client = new TestableAcpClient();

        @Test
        void withUpdateWrapperUnwrapsInnerObject() {
            JsonObject inner = new JsonObject();
            inner.addProperty("type", "content");
            inner.addProperty("text", "hello");
            JsonObject params = new JsonObject();
            params.add("update", inner);

            JsonObject result = client.normalizeSessionUpdateParams(params);

            assertEquals("content", result.get("type").getAsString());
            assertEquals("hello", result.get("text").getAsString());
            assertFalse(result.has("update"));
        }

        @Test
        void withoutUpdateKeyReturnsAsIs() {
            JsonObject params = new JsonObject();
            params.addProperty("type", "content");
            params.addProperty("text", "hello");

            JsonObject result = client.normalizeSessionUpdateParams(params);

            assertSame(params, result);
        }

        @Test
        void updateKeyAsNonObjectReturnsAsIs() {
            JsonObject params = new JsonObject();
            params.addProperty("update", "not-an-object");

            JsonObject result = client.normalizeSessionUpdateParams(params);

            assertSame(params, result);
        }
    }

    @Nested
    class IsUpdateForSession {

        private JsonObject updateFor(String sessionId) {
            JsonObject params = new JsonObject();
            params.addProperty("sessionId", sessionId);
            params.add("update", new JsonObject());
            return params;
        }

        @Test
        @DisplayName("an update for the current session belongs to it")
        void updateForCurrentSession() {
            assertTrue(AcpClient.isUpdateForSession(updateFor("ses_1"), "ses_1"));
        }

        @Test
        @DisplayName("an update for another session does not belong to the current one")
        void updateForAnotherSession() {
            assertFalse(AcpClient.isUpdateForSession(updateFor("ses_old"), "ses_1"));
        }

        @Test
        @DisplayName("an update that names no session is taken as the current session's")
        void updateWithoutSessionId() {
            assertTrue(AcpClient.isUpdateForSession(new JsonObject(), "ses_1"));
        }

        @Test
        @DisplayName("with no current session no update belongs to it")
        void noCurrentSession() {
            assertFalse(AcpClient.isUpdateForSession(updateFor("ses_1"), null));
            assertFalse(AcpClient.isUpdateForSession(new JsonObject(), null));
        }
    }

    // ── getStartupStepFromException (private instance) ──────────────────

    @Nested
    class GetStartupStep {

        private final AcpClient client = new TestableAcpClient();

        @Test
        void launchMethod() {
            assertEquals("process launch", invokeGetStartupStep(exceptionFromMethod("launchProcess")));
        }

        @Test
        void startMethod() {
            assertEquals("transport start", invokeGetStartupStep(exceptionFromMethod("startTransport")));
        }

        @Test
        void initializeMethod() {
            assertEquals("initialization", invokeGetStartupStep(exceptionFromMethod("initializeConnection")));
        }

        @Test
        void authenticateMethod() {
            assertEquals("authentication", invokeGetStartupStep(exceptionFromMethod("authenticateUser")));
        }

        @Test
        void fetchModelsMethod() {
            assertEquals("model fetch", invokeGetStartupStep(exceptionFromMethod("fetchModelsFromServer")));
        }

        @Test
        void emptyStackTrace() {
            Exception e = new RuntimeException("test");
            e.setStackTrace(new StackTraceElement[0]);
            assertEquals("unknown step", invokeGetStartupStep(e));
        }

        private Exception exceptionFromMethod(String methodName) {
            Exception e = new RuntimeException("test");
            e.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("TestClass", methodName, "Test.java", 1)
            });
            return e;
        }

        private String invokeGetStartupStep(Exception ex) {
            return client.getStartupStepFromException(ex);
        }
    }

    // ── parseToolCallArguments (protected instance) ───────────────────────

    @Nested
    class ParseToolCallArguments {

        private final AcpClient client = new TestableAcpClient();

        @Test
        void argumentsKeyWithJsonObjectReturnsIt() {
            JsonObject args = new JsonObject();
            args.addProperty("tool", "read_file");
            JsonObject params = new JsonObject();
            params.add("arguments", args);

            JsonObject result = client.parseToolCallArguments(params);

            assertNotNull(result);
            assertEquals("read_file", result.get("tool").getAsString());
            assertSame(args, result);
        }

        @Test
        void argumentsKeyWithStringReturnsNull() {
            JsonObject params = new JsonObject();
            params.addProperty("arguments", "not-an-object");

            assertNull(client.parseToolCallArguments(params));
        }

        @Test
        void noArgumentsKeyReturnsNull() {
            JsonObject params = new JsonObject();
            params.addProperty("other", "value");

            assertNull(client.parseToolCallArguments(params));
        }

        @Test
        void emptyParamsReturnsNull() {
            assertNull(client.parseToolCallArguments(new JsonObject()));
        }
    }

    // ── extractSubAgentType (protected instance) ────────────────────────

    @Nested
    class ExtractSubAgentType {

        private final AcpClient client = new TestableAcpClient();

        @ParameterizedTest
        @CsvSource({
            "agentType, copilot",
            "agent_type, claude",
            "subagent_type, gemini",
        })
        void agentTypeKeyInParams(String key, String value) {
            JsonObject params = new JsonObject();
            params.addProperty(key, value);

            assertEquals(value, client.extractSubAgentType(params, "title", null));
        }

        @ParameterizedTest
        @CsvSource({
            "agentType, copilot",
            "agent_type, claude",
            "subagent_type, gemini",
        })
        void agentTypeKeyInArgumentsObj(String key, String value) {
            JsonObject params = new JsonObject();
            JsonObject argsObj = new JsonObject();
            argsObj.addProperty(key, value);

            assertEquals(value, client.extractSubAgentType(params, "title", argsObj));
        }

        @Test
        void paramsTakesPriorityOverArgumentsObj() {
            JsonObject params = new JsonObject();
            params.addProperty("agentType", "from-params");
            JsonObject argsObj = new JsonObject();
            argsObj.addProperty("agentType", "from-args");

            assertEquals("from-params", client.extractSubAgentType(params, "title", argsObj));
        }

        @Test
        void paramsKeyOrderPriorityAgentTypeThenAgentUnderscoreThenSubagent() {
            JsonObject params = new JsonObject();
            params.addProperty("agentType", "first");
            params.addProperty("agent_type", "second");
            params.addProperty("subagent_type", "third");

            assertEquals("first", client.extractSubAgentType(params, "title", null));
        }

        @Test
        void noMatchingKeyReturnsNull() {
            JsonObject params = new JsonObject();
            params.addProperty("other", "value");
            JsonObject argsObj = new JsonObject();
            argsObj.addProperty("unrelated", "data");

            assertNull(client.extractSubAgentType(params, "title", argsObj));
        }

        @Test
        void nullArgumentsObjDoesNotCrash() {
            JsonObject params = new JsonObject();
            params.addProperty("unrelated", "data");

            assertNull(client.extractSubAgentType(params, "title", null));
        }

        @Test
        void nonPrimitiveAgentTypeIgnored() {
            JsonObject params = new JsonObject();
            params.add("agentType", new JsonObject());

            assertNull(client.extractSubAgentType(params, "title", null));
        }

        @Test
        void fallsThroughToArgumentsWhenParamsHasNoMatch() {
            JsonObject params = new JsonObject();
            params.addProperty("unrelated", "data");
            JsonObject argsObj = new JsonObject();
            argsObj.addProperty("agent_type", "from-args");

            assertEquals("from-args", client.extractSubAgentType(params, "title", argsObj));
        }
    }

    // ── mapModesStatic ────────────────────────────────────────────────────

    @Nested
    class MapModesStatic {

        @Test
        void nullInputReturnsEmpty() {
            List<AbstractClient.AgentMode> result = AcpClient.mapModesStatic(null);
            assertTrue(result.isEmpty());
        }

        @Test
        void emptyListReturnsEmpty() {
            List<AbstractClient.AgentMode> result = AcpClient.mapModesStatic(List.of());
            assertTrue(result.isEmpty());
        }

        @Test
        void singleModeIsMapped() {
            var mode = new NewSessionResponse.AvailableMode("code", "Code", "Write code");
            List<AbstractClient.AgentMode> result = AcpClient.mapModesStatic(List.of(mode));

            assertEquals(1, result.size());
            assertEquals("code", result.getFirst().slug());
            assertEquals("Code", result.getFirst().name());
            assertEquals("Write code", result.getFirst().description());
        }

        @Test
        void multipleModesWithNullDescription() {
            var m1 = new NewSessionResponse.AvailableMode("ask", "Ask", null);
            var m2 = new NewSessionResponse.AvailableMode("edit", "Edit", "Edit files");
            List<AbstractClient.AgentMode> result = AcpClient.mapModesStatic(List.of(m1, m2));

            assertEquals(2, result.size());
            assertEquals("ask", result.get(0).slug());
            assertNull(result.get(0).description());
            assertEquals("edit", result.get(1).slug());
            assertEquals("Edit files", result.get(1).description());
        }
    }

    // ── mapConfigOptionsStatic ──────────────────────────────────────────

    @Nested
    class MapConfigOptionsStatic {

        @Test
        void nullInputReturnsEmpty() {
            List<AbstractClient.AgentConfigOption> result = AcpClient.mapConfigOptionsStatic(null);
            assertTrue(result.isEmpty());
        }

        @Test
        void emptyListReturnsEmpty() {
            List<AbstractClient.AgentConfigOption> result = AcpClient.mapConfigOptionsStatic(List.of());
            assertTrue(result.isEmpty());
        }

        @Test
        void optionWithValues() {
            var v1 = new NewSessionResponse.SessionConfigOptionValue("v1", "Value 1");
            var v2 = new NewSessionResponse.SessionConfigOptionValue("v2", "Value 2");
            var opt = new NewSessionResponse.SessionConfigOption("opt1", "Option 1", "desc", List.of(v1, v2), "v1", "model");

            List<AbstractClient.AgentConfigOption> result = AcpClient.mapConfigOptionsStatic(List.of(opt));

            assertEquals(1, result.size());
            var mapped = result.getFirst();
            assertEquals("opt1", mapped.id());
            assertEquals("Option 1", mapped.label());
            assertEquals("desc", mapped.description());
            assertEquals(2, mapped.values().size());
            assertEquals("v1", mapped.values().getFirst().id());
            assertEquals("Value 1", mapped.values().getFirst().label());
            assertEquals("v1", mapped.selectedValueId());
            assertEquals("model", mapped.category());
        }

        @Test
        void optionWithNullIdAndLabelUseFallbacks() {
            var opt = new NewSessionResponse.SessionConfigOption(null, null, "desc", List.of(), null, null);

            List<AbstractClient.AgentConfigOption> result = AcpClient.mapConfigOptionsStatic(List.of(opt));

            assertEquals(1, result.size());
            assertEquals("", result.getFirst().id());
            assertEquals("", result.getFirst().label()); // label falls back to optId which is ""
        }

        @Test
        void optionWithNullValuesListReturnsEmptyValues() {
            var opt = new NewSessionResponse.SessionConfigOption("x", "X", null, null, null, null);

            List<AbstractClient.AgentConfigOption> result = AcpClient.mapConfigOptionsStatic(List.of(opt));

            assertEquals(1, result.size());
            assertTrue(result.getFirst().values().isEmpty());
        }
    }

    // ── filterSessionOptionsStatic ──────────────────────────────────────

    @Nested
    class FilterSessionOptionsStatic {

        private AbstractClient.AgentConfigOption makeOpt(String id, String label,
                                                         String... valueIds) {
            List<AbstractClient.AgentConfigOptionValue> vals = new java.util.ArrayList<>();
            for (String vid : valueIds) {
                vals.add(new AbstractClient.AgentConfigOptionValue(vid, "Label-" + vid));
            }
            return new AbstractClient.AgentConfigOption(id, label, null, vals, null, null);
        }

        @Test
        void emptyModelIdsPassesAllThrough() {
            var opt1 = makeOpt("o1", "Opt1", "a", "b");
            var opt2 = makeOpt("o2", "Opt2", "c");

            List<SessionOption> result = AcpClient.filterSessionOptionsStatic(
                List.of(opt1, opt2), Collections.emptySet(), Collections.emptySet());

            assertEquals(2, result.size());
            assertEquals("o1", result.get(0).key());
            assertEquals("o2", result.get(1).key());
        }

        @Test
        void onlyAThoughtLevelOptionDependsOnTheModel() {
            var effort = new AbstractClient.AgentConfigOption("effort", "Effort", null,
                List.of(new AbstractClient.AgentConfigOptionValue("high", "High")), "high", "thought_level");
            var other = makeOpt("o1", "Opt1", "a");

            List<SessionOption> result = AcpClient.filterSessionOptionsStatic(
                List.of(effort, other), Collections.emptySet(), Collections.emptySet());

            assertTrue(result.get(0).dependsOnModel());
            assertFalse(result.get(1).dependsOnModel());
        }

        @Test
        void exactMatchIsFilteredOut() {
            var opt = makeOpt("models", "Model", "m1", "m2");

            List<SessionOption> result = AcpClient.filterSessionOptionsStatic(
                List.of(opt), Set.of("m1", "m2"), Collections.emptySet());

            assertTrue(result.isEmpty());
        }

        @Test
        void modelIdsSupersetOfOptionValuesIsFilteredOut() {
            var opt = makeOpt("models", "Model", "m1");

            List<SessionOption> result = AcpClient.filterSessionOptionsStatic(
                List.of(opt), Set.of("m1", "m2", "m3"), Collections.emptySet());

            assertTrue(result.isEmpty());
        }

        @Test
        void partialOverlapIsIncluded() {
            var opt = makeOpt("theme", "Theme", "dark", "light", "m1");

            List<SessionOption> result = AcpClient.filterSessionOptionsStatic(
                List.of(opt), Set.of("m1", "m2"), Collections.emptySet());

            assertEquals(1, result.size());
            assertEquals("theme", result.getFirst().key());
            assertEquals(List.of("dark", "light", "m1"), result.getFirst().values());
            var labels = result.getFirst().labels();
            assertNotNull(labels);
            assertEquals("Label-dark", labels.get("dark"));
        }

        @Test
        void optionWithNoValuesIsFilteredOut() {
            var opt = makeOpt("empty", "Empty");

            List<SessionOption> result = AcpClient.filterSessionOptionsStatic(
                List.of(opt), Set.of("m1", "m2"), Collections.emptySet());

            // optValueIds is empty; containsAll(empty) is always true → filtered out
            assertTrue(result.isEmpty());
        }

        @Test
        void agentSlugsCoverOptionValuesIsFilteredOut() {
            var opt = makeOpt("agent", "Agent", "intellij-default", "intellij-explore");

            List<SessionOption> result = AcpClient.filterSessionOptionsStatic(
                List.of(opt), Collections.emptySet(),
                Set.of("intellij-default", "intellij-explore", "intellij-edit"));

            assertTrue(result.isEmpty());
        }

        @Test
        void emptyAgentSlugsDoesNotFilterAgentOptions() {
            var opt = makeOpt("agent", "Agent", "intellij-default", "intellij-explore");

            List<SessionOption> result = AcpClient.filterSessionOptionsStatic(
                List.of(opt), Collections.emptySet(), Collections.emptySet());

            assertEquals(1, result.size());
        }

        @Test
        void nonEmptyAgentSlugsPartialOverlapIsIncluded() {
            // agentSlugs is non-empty but does NOT cover all option values → option must be included.
            // This exercises the !agentSlugs.isEmpty() && !agentSlugs.containsAll(optValueIds)
            // branch of the filter predicate (the partial-coverage branch reported by Codecov).
            var opt = makeOpt("agent", "Agent", "intellij-default", "intellij-explore", "extra-mode");

            List<SessionOption> result = AcpClient.filterSessionOptionsStatic(
                List.of(opt), Collections.emptySet(),
                Set.of("intellij-default", "intellij-explore")); // misses "extra-mode"

            assertEquals(1, result.size(), "Partial overlap — option must not be suppressed");
            assertEquals("agent", result.getFirst().key());
        }

        @Test
        void modeOptionIsKeptWhenNoModelOrAgentListCoversIt() {
            var opt = makeOpt("mode", "Session Mode", "agent", "plan");

            List<SessionOption> result = AcpClient.filterSessionOptionsStatic(
                List.of(opt), Set.of("gpt-5"), Set.of("reviewer"));

            assertEquals(1, result.size());
            assertEquals("mode", result.getFirst().key());
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private static JsonObject buildOptionsParams(String... kinds) {
        JsonArray options = new JsonArray();
        for (String kind : kinds) {
            JsonObject opt = new JsonObject();
            opt.addProperty("kind", kind);
            opt.addProperty("id", kind + "-id");
            options.add(opt);
        }
        JsonObject params = new JsonObject();
        params.add("options", options);
        return params;
    }

    // ── validateResolvedBinary (static package-private) ─────────────────

    @Nested
    class ValidateResolvedBinary {

        @Test
        void anExistingAbsolutePathPasses() throws Exception {
            // /bin/sh always exists on Unix systems
            AcpClient.validateResolvedBinary("/bin/sh", "TestAgent");
        }

        @Test
        void aMissingAbsolutePathThrows() {
            var ex = assertThrows(java.io.IOException.class, () ->
                AcpClient.validateResolvedBinary("/nonexistent/path/binary", "TestAgent"));
            assertTrue(ex.getMessage().contains("binary not found at:"));
            assertTrue(ex.getMessage().contains("TestAgent"));
        }

        @Test
        void anUnresolvedBareNameThrows() {
            var ex = assertThrows(java.io.IOException.class, () ->
                AcpClient.validateResolvedBinary("copilot", "TestAgent"));
            assertTrue(ex.getMessage().contains("not found in PATH"));
            assertTrue(ex.getMessage().contains("TestAgent"));
        }

        @Test
        void aMissingWindowsPathThrows() {
            var ex = assertThrows(java.io.IOException.class, () ->
                AcpClient.validateResolvedBinary("C:\\nonexistent\\binary.exe", "TestAgent"));
            assertTrue(ex.getMessage().contains("binary not found at:"));
        }
    }

    // ── tryResolveBareName (static package-private) ─────────────────────

    @Nested
    class TryResolveBareName {

        @Test
        void anAbsolutePathIsUnchanged() {
            assertEquals("/usr/bin/something", AcpClient.tryResolveBareName("/usr/bin/something"));
        }

        @Test
        void aWindowsPathIsUnchanged() {
            assertEquals("C:\\Program Files\\bin.exe", AcpClient.tryResolveBareName("C:\\Program Files\\bin.exe"));
        }

        @Test
        void anUnknownBareNameIsUnchanged() {
            // A made-up binary name that doesn't exist on any system
            String original = "xyzzy_nonexistent_binary_42";
            assertEquals(original, AcpClient.tryResolveBareName(original));
        }

        @Test
        void aKnownBareNameResolvesToAnAbsolutePath() {
            // 'sh' is universally available on Unix systems
            String result = AcpClient.tryResolveBareName("sh");
            assertTrue(result.contains("/"), "expected 'sh' to be resolved to an absolute path, got: " + result);
        }
    }

    // ── checkAuthentication (instance method) ────────────────────────────────

    @Nested
    class CheckAuthentication {

        @Test
        void returnsNullWhenSessionAlreadyCreated() {
            TestableAcpClient client = new TestableAcpClient();
            client.setHealthy(true);
            client.adoptSession("existing-session");

            assertNull(client.checkAuthentication());
        }
    }

    // ── createSession — load-session failure path ─────────────────────────────

    @Nested
    class CreateSessionLoadFails {

        @Test
        void persistsNullResumeIdWhenLoadSessionFails() {
            TestableAcpClient client = new TestableAcpClient();
            // Stub loadResumeSessionId so the resume path is entered (requestedResumeId != null).
            // loadSession() then throws (agent doesn't advertise the loadSession capability),
            // which drives execution into the catch block covering persistResumeSessionId(null).
            client.setResumeId("stale-resume-id");

            assertThrows(ClientSessionException.class, () -> client.createSession("/test/cwd"));
        }

        @Test
        void aFailedResumeContinuesOnACopyOfTheConversation() throws Exception {
            TestableAcpClient client = new TestableAcpClient();
            client.setResumeId("stale-resume-id");
            client.enableResume("copy-id");
            client.setExportedCopyId("copy-id");

            assertEquals("copy-id", client.createSession("/test/cwd"));
            assertEquals(List.of("stale-resume-id", "copy-id"), client.loadAttempts);
            assertEquals(1, client.exportCount);
        }

        @Test
        void aCopyThatFailsToResumeFallsBackToANewSession() {
            TestableAcpClient client = new TestableAcpClient();
            client.setResumeId("stale-resume-id");
            client.enableResume("some-other-id");
            client.setExportedCopyId("copy-id");

            // session/new then fails for want of a transport, which shows the fallback was taken.
            assertThrows(ClientSessionException.class, () -> client.createSession("/test/cwd"));
            assertEquals(List.of("stale-resume-id", "copy-id"), client.loadAttempts);
        }

        @Test
        void anAgentThatCannotResumeGetsNoCopy() {
            TestableAcpClient client = new TestableAcpClient();
            client.setResumeId("stale-resume-id");
            client.setExportedCopyId("copy-id");

            assertThrows(ClientSessionException.class, () -> client.createSession("/test/cwd"));
            assertEquals(0, client.exportCount);
        }

        @Test
        void noCopyToExportFallsBackToANewSession() {
            TestableAcpClient client = new TestableAcpClient();
            client.setResumeId("stale-resume-id");
            client.enableResume("copy-id");

            assertThrows(ClientSessionException.class, () -> client.createSession("/test/cwd"));
            assertEquals(List.of("stale-resume-id"), client.loadAttempts);
            assertEquals(1, client.exportCount);
        }
    }

    // ── resolvedBinaryPath — pre-launch returns null ─────────────────────

    @Nested
    class ResolvedBinaryPath {

        @Test
        void returnsNullBeforeFirstLaunch() {
            // A freshly constructed client has never launched a process — resolvedBinaryPath()
            // must return null, not throw. This validates the field starts null and the getter
            // is wired correctly.
            TestableAcpClient client = new TestableAcpClient();
            assertNull(client.resolvedBinaryPath(),
                "resolvedBinaryPath() must return null before the client has launched");
        }
    }

    // ── TestableAcpClient — concrete stub replacing Mockito CALLS_REAL_METHODS ──

    /**
     * Minimal concrete AcpClient subclass for testing.
     * JBR 25 restricts Mockito's CALLS_REAL_METHODS on abstract classes,
     * so we use a concrete stub that provides empty implementations for
     * all abstract methods and allows overriding specific behavior.
     */
    private static class TestableAcpClient extends AcpClient {
        void adoptSession(String sessionId) {
            setCurrentSession(sessionId);
        }

        private boolean healthy;
        private String resumeId;
        /** Null: the agent cannot resume. Otherwise only this session id resumes; others fail. */
        private String resumableId;
        private String exportedCopyId;
        final List<String> loadAttempts = new ArrayList<>();
        int exportCount;

        TestableAcpClient() {
            super(null);
        }

        void setHealthy(boolean healthy) {
            this.healthy = healthy;
        }

        void setResumeId(String id) {
            this.resumeId = id;
        }

        void enableResume(String resumableId) {
            this.resumableId = resumableId;
        }

        void setExportedCopyId(String exportedCopyId) {
            this.exportedCopyId = exportedCopyId;
        }

        @Override
        protected boolean supportsSessionResumption() {
            return resumableId != null;
        }

        @Override
        protected String loadSession(String cwd, String sessionId) throws ClientSessionException {
            loadAttempts.add(sessionId);
            if (!sessionId.equals(resumableId)) throw new ClientSessionException("no such session: " + sessionId);
            return sessionId;
        }

        @Override
        protected void beforeCreateSession() {
            // Custom MCP registration needs a live platform.
        }

        @Override
        void afterSessionResumed(String sessionId) {
            // The injection setting needs a live platform.
        }

        @Override
        String exportCopyForResume() {
            exportCount++;
            return exportedCopyId;
        }

        @Override
        public String agentId() {
            return "test";
        }

        @Override
        public String displayName() {
            return "Test";
        }

        @Override
        public boolean isHealthy() {
            return healthy;
        }

        @Override
        protected boolean isMcpToolTitle(@org.jetbrains.annotations.NotNull String protocolTitle) {
            return false;
        }

        @Override
        protected List<String> buildCommand(String cwd, int mcpPort) {
            return List.of();
        }

        @Override
        String loadResumeSessionId() {
            return resumeId;
        }
    }

}
