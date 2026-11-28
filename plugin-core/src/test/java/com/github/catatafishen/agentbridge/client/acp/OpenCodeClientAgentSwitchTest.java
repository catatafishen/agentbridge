package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.acp.protocol.InitializeResponse;
import com.github.catatafishen.agentbridge.acp.protocol.NewSessionResponse;
import com.github.catatafishen.agentbridge.client.AbstractClient;
import com.github.catatafishen.agentbridge.client.acp.transport.JsonRpcTransport;
import com.github.catatafishen.agentbridge.model.SessionUpdate;
import com.intellij.openapi.project.Project;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Pins the OpenCode v2 live agent switch: the {@code build}/{@code plan} session modes are
 * exposed as the {@code mode} config option and a switch applies to the live session via
 * {@code session/set_config_option(configId=mode)} (verified against v2.0.27: the agent's
 * self-reported mode changes in-session; {@code general}/{@code explore} are rejected with
 * -32602 "mode not found" and are Task-tool subagents, not primary modes). The menu must not
 * restart the process for switchable slugs, and a selection stored before the session existed
 * is applied on session creation.
 */
class OpenCodeClientAgentSwitchTest {

    /** Records every request; each response future is pre-completed from a script. */
    private static final class StubTransport extends JsonRpcTransport {
        static final class Call {
            final String method;
            final JsonObject params;
            Call(String method, JsonObject params) { this.method = method; this.params = params; }
        }

        final List<Call> calls = new ArrayList<>();
        private final java.util.Deque<JsonElement> scriptedResults = new java.util.ArrayDeque<>();

        void scriptResult(String json) {
            scriptedResults.add(JsonParser.parseString(json));
        }

        @Override
        public CompletableFuture<JsonElement> sendRequest(String method, JsonObject params) {
            calls.add(new Call(method, params));
            CompletableFuture<JsonElement> future = new CompletableFuture<>();
            future.complete(scriptedResults.isEmpty() ? new JsonObject() : scriptedResults.pop());
            return future;
        }

        int countOf(String method) {
            return (int) calls.stream().filter(c -> c.method.equals(method)).count();
        }
    }

    /** Echo carrying the v2 mode option (values build/plan, current build) + effort. */
    private static final String MODE_ECHO =
        "{\"configOptions\":[" +
            "{\"id\":\"mode\",\"name\":\"Session Mode\",\"category\":\"mode\",\"type\":\"select\"," +
            "\"currentValue\":\"build\",\"options\":[{\"value\":\"build\",\"name\":\"Build\"},{\"value\":\"plan\",\"name\":\"Plan\"}]}," +
            "{\"id\":\"effort\",\"name\":\"Effort\",\"category\":\"thought_level\",\"type\":\"select\"," +
            "\"currentValue\":\"default\",\"options\":[{\"value\":\"low\",\"name\":\"Low\"},{\"value\":\"default\",\"name\":\"Default\"}]}" +
            "]}";

    private static OpenCodeClient client(StubTransport transport, String version) throws Exception {
        OpenCodeClient client = new OpenCodeClient(mock(Project.class), transport);
        Field capabilities = AcpClient.class.getDeclaredField("capabilities");
        capabilities.setAccessible(true);
        capabilities.set(client, new InitializeResponse(
            1, new InitializeResponse.AgentInfo("OpenCode", null, version), null, null));
        return client;
    }

    private static void setActiveSession(AbstractClient client, String sessionId) throws Exception {
        Field session = AbstractClient.class.getDeclaredField("currentSessionId");
        session.setAccessible(true);
        session.set(client, sessionId);
    }

    /** Marks session setup as finished, as createSession does once the response is processed. */
    private static void settleSession(AcpClient client) {
        client.markSessionModeSettled();
    }

    /** A config_option_update carrying a mode option with the given id, category and current value. */
    private static SessionUpdate.ConfigOptionsChanged modeUpdate(String id, String category, String current,
                                                                String... values) {
        List<NewSessionResponse.SessionConfigOptionValue> vals = new ArrayList<>();
        for (String v : values) {
            vals.add(new NewSessionResponse.SessionConfigOptionValue(v, Character.toUpperCase(v.charAt(0)) + v.substring(1)));
        }
        return new SessionUpdate.ConfigOptionsChanged(List.of(
            new NewSessionResponse.SessionConfigOption(id, "Session Mode", null, vals, current, category)));
    }

    /** Seeds the option state the way a real session/new + echo would. */
    private static void seedModeState(OpenCodeClient client, StubTransport transport) {
        transport.scriptResult(MODE_ECHO);
        client.setConfigOption("ses-1", "mode", "build");
    }

    @Test
    void v2LiveSwitchSendsModeConfigOption() throws Exception {
        StubTransport transport = new StubTransport();
        OpenCodeClient client = client(transport, "2.0.27");
        seedModeState(client, transport);
        setActiveSession(client, "ses-1");
        transport.calls.clear();

        assertTrue(client.canSwitchAgentLive("plan"));
        client.setCurrentAgentSlug("plan");

        assertEquals(1, transport.countOf("session/set_config_option"));
        StubTransport.Call call = transport.calls.get(0);
        assertEquals("ses-1", call.params.get("sessionId").getAsString());
        assertEquals("mode", call.params.get("configId").getAsString());
        assertEquals("plan", call.params.get("value").getAsString());
    }

    @Test
    void nonModeSlugsAreNotLiveSwitchable() throws Exception {
        StubTransport transport = new StubTransport();
        OpenCodeClient client = client(transport, "2.0.27");
        seedModeState(client, transport);
        setActiveSession(client, "ses-1");
        transport.calls.clear();

        // general/explore are Task-tool subagents on v2, not primary modes
        assertFalse(client.canSwitchAgentLive("general"));
        assertFalse(client.canSwitchAgentLive("explore"));
        client.setCurrentAgentSlug("general");
        assertEquals(0, transport.calls.size(), "no request may be sent for a non-mode slug");
    }

    @Test
    void v1KeepsRestartFlow() throws Exception {
        StubTransport transport = new StubTransport();
        OpenCodeClient client = client(transport, "1.179.7");
        seedModeState(client, transport);
        setActiveSession(client, "ses-1");
        transport.calls.clear();

        assertFalse(client.canSwitchAgentLive("plan"));
        client.setCurrentAgentSlug("plan");
        assertEquals(0, transport.calls.size(), "v1 has no config-option channel");
    }

    @Test
    void selectionBeforeSessionIsAppliedOnSessionCreated() throws Exception {
        StubTransport transport = new StubTransport();
        OpenCodeClient client = client(transport, "2.0.27");
        seedModeState(client, transport);
        transport.calls.clear(); // drop the seeding call
        // no active session yet
        client.setCurrentAgentSlug("plan");
        assertEquals(0, transport.countOf("session/set_config_option"),
            "no live session yet: the switch must be deferred, not sent");

        client.onSessionCreated("ses-2");
        assertEquals(1, transport.countOf("session/set_config_option"));
        StubTransport.Call call = transport.calls.stream()
            .filter(c -> c.method.equals("session/set_config_option")).findFirst().orElseThrow();
        assertEquals("ses-2", call.params.get("sessionId").getAsString());
        assertEquals("plan", call.params.get("value").getAsString());
    }

    @Test
    void sessionAlreadyRunningSelectedModeSendsNothing() throws Exception {
        StubTransport transport = new StubTransport();
        OpenCodeClient client = client(transport, "2.0.27");
        seedModeState(client, transport); // mode option current = build
        transport.calls.clear();

        client.setCurrentAgentSlug("build"); // matches the session's reported mode
        client.onSessionCreated("ses-3");
        assertEquals(0, transport.calls.size(),
            "redundant mode switch must not be sent");
    }

    @Test
    void modeChangedByTheAgentMovesTheAgentSelection() throws Exception {
        StubTransport transport = new StubTransport();
        OpenCodeClient client = client(transport, "2.0.27");
        seedModeState(client, transport);
        setActiveSession(client, "ses-1");
        settleSession(client);
        transport.calls.clear();

        client.deliverUpdate(modeUpdate("mode", "mode", "plan", "build", "plan"));

        assertEquals("plan", client.getCurrentAgentSlug());
        assertEquals("plan", client.getCurrentModeSlug());
        assertEquals(0, transport.calls.size(), "following the agent must not send its own mode back");
    }

    @Test
    void newSessionStartsFromTheUsersChoiceAfterTheAgentChangedMode() throws Exception {
        StubTransport transport = new StubTransport();
        OpenCodeClient client = client(transport, "2.0.27");
        seedModeState(client, transport);
        client.setCurrentAgentSlug("plan"); // the user's choice, before the session
        setActiveSession(client, "ses-1");
        settleSession(client);
        client.deliverUpdate(modeUpdate("mode", "mode", "build", "build", "plan")); // the agent leaves plan
        assertEquals("build", client.getCurrentAgentSlug());
        transport.calls.clear();

        client.beginSessionModeSetup(); // as createSession does for the next session
        assertEquals("plan", client.getCurrentAgentSlug());
        client.deliverUpdate(modeUpdate("mode", "mode", "build", "build", "plan")); // the new session's default
        client.onSessionCreated("ses-5");

        StubTransport.Call call = transport.calls.stream()
            .filter(c -> c.method.equals("session/set_config_option")).findFirst().orElseThrow();
        assertEquals("ses-5", call.params.get("sessionId").getAsString());
        assertEquals("plan", call.params.get("value").getAsString());
    }

    @Test
    void newSessionWithoutAChoiceStartsFromTheDefaultAgent() throws Exception {
        StubTransport transport = new StubTransport();
        OpenCodeClient client = client(transport, "2.0.27");
        seedModeState(client, transport);
        setActiveSession(client, "ses-1");
        settleSession(client);
        client.deliverUpdate(modeUpdate("mode", "mode", "plan", "build", "plan")); // the agent enters plan

        client.beginSessionModeSetup();

        assertEquals("build", client.getCurrentAgentSlug(), "the agent's switch must not outlive its session");
    }

    @Test
    void newSessionStartsFromTheUsersModeAfterTheAgentChangedIt() throws Exception {
        StubTransport transport = new StubTransport();
        OpenCodeClient client = client(transport, "2.0.27");
        seedModeState(client, transport);
        client.setCurrentModeSlug("plan");
        settleSession(client);
        client.deliverUpdate(modeUpdate("mode", "mode", "build", "build", "plan"));
        assertEquals("build", client.getCurrentModeSlug());

        client.beginSessionModeSetup();

        assertEquals("plan", client.getCurrentModeSlug());
    }

    @Test
    void updateDuringSessionSetupKeepsTheStoredSelection() throws Exception {
        StubTransport transport = new StubTransport();
        OpenCodeClient client = client(transport, "2.0.27");
        seedModeState(client, transport);
        transport.calls.clear();
        client.setCurrentAgentSlug("plan"); // stored choice, no session yet

        // e.g. replayed by session/resume before onSessionCreated has applied the choice
        client.deliverUpdate(modeUpdate("mode", "mode", "build", "build", "plan"));
        assertEquals("plan", client.getCurrentAgentSlug());

        client.onSessionCreated("ses-4");
        StubTransport.Call call = transport.calls.stream()
            .filter(c -> c.method.equals("session/set_config_option")).findFirst().orElseThrow();
        assertEquals("plan", call.params.get("value").getAsString());
    }

    @Test
    void modeOptionIsFoundByCategoryAndSwitchedByItsOwnId() throws Exception {
        StubTransport transport = new StubTransport();
        OpenCodeClient client = client(transport, "2.0.27");
        client.deliverUpdate(modeUpdate("agent_mode", "mode", "build", "build", "plan", "reviewer"));
        setActiveSession(client, "ses-1");
        settleSession(client);
        transport.calls.clear();

        assertTrue(client.canSwitchAgentLive("reviewer"));
        client.setCurrentAgentSlug("reviewer");

        StubTransport.Call call = transport.calls.get(0);
        assertEquals("session/set_config_option", call.method);
        assertEquals("agent_mode", call.params.get("configId").getAsString());
        assertEquals("reviewer", call.params.get("value").getAsString());
    }

    @Test
    void v2AgentMenuIsTheAdvertisedModesInTheirOrder() throws Exception {
        StubTransport transport = new StubTransport();
        OpenCodeClient client = client(transport, "2.0.27");
        client.deliverUpdate(modeUpdate("mode", "mode", "build", "plan", "build", "reviewer"));

        List<AbstractClient.AgentMode> agents = client.getAvailableAgents();

        assertEquals(List.of("plan", "build", "reviewer"), agents.stream().map(AbstractClient.AgentMode::slug).toList());
        assertEquals("Reviewer", agents.get(2).name());
        assertNotNull(agents.get(1).description(), "built-in descriptions are kept");
    }

    @Test
    void agentMenuFallsBackToKnownAgentsWithoutAModeOption() throws Exception {
        OpenCodeClient v2 = client(new StubTransport(), "2.0.27");
        assertEquals(List.of("build", "plan"),
            v2.getAvailableAgents().stream().map(AbstractClient.AgentMode::slug).limit(2).toList());

        OpenCodeClient v1 = client(new StubTransport(), "1.179.7");
        v1.deliverUpdate(modeUpdate("mode", "mode", "build", "build"));
        assertTrue(v1.getAvailableAgents().stream().anyMatch(a -> a.slug().equals("general")),
            "v1 has no mode channel, so its menu stays the local list");
    }

    @Test
    void agentsFromModeOptionUsesKnownNamesOnlyWhenTheAgentSentNone() {
        List<AbstractClient.AgentMode> known = List.of(
            new AbstractClient.AgentMode("build", "Build", "full access"),
            new AbstractClient.AgentMode("docs", "Docs writer", "writes docs"));
        List<AbstractClient.AgentConfigOptionValue> values = List.of(
            new AbstractClient.AgentConfigOptionValue("build", "Build it"),
            new AbstractClient.AgentConfigOptionValue("docs", "docs"),
            new AbstractClient.AgentConfigOptionValue("new", "new"));

        List<AbstractClient.AgentMode> agents = OpenCodeClient.agentsFromModeOption(values, known);

        assertEquals(new AbstractClient.AgentMode("build", "Build it", "full access"), agents.get(0));
        assertEquals(new AbstractClient.AgentMode("docs", "Docs writer", "writes docs"), agents.get(1));
        assertEquals(new AbstractClient.AgentMode("new", "new", null), agents.get(2));
    }

    @Test
    void promptCarriesNoModeSlug() throws Exception {
        OpenCodeClient client = client(new StubTransport(), "2.0.27");
        client.setCurrentAgentSlug("plan");

        assertNull(client.getEffectiveModeSlug(), "ACP's session/prompt has no mode field");
    }

    @Test
    void v1PromptKeepsTheModeSlug() throws Exception {
        OpenCodeClient client = client(new StubTransport(), "1.179.7");
        client.setCurrentAgentSlug("plan");

        assertEquals("plan", client.getEffectiveModeSlug(), "v1 has no other channel for the selected agent");
    }
}
