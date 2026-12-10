package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.client.acp.transport.JsonRpcTransport;
import com.intellij.openapi.project.Project;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A model change goes through {@code session/set_config_option(configId=model)} and applies the
 * {@code configOptions} array echoed in the response. OpenCode pushes no {@code config_option_update}
 * for it, so the echo is the only channel for cross-effects such as effort resetting to the model's
 * default.
 */
class OpenCodeClientModelEchoTest {

    /**
     * Transport stub: records the last request and hands out a pre-completed
     * future as the response, so {@code sendSetModel}'s blocking wait and the
     * echo application both run synchronously.
     */
    private static final class StubTransport extends JsonRpcTransport {
        String lastMethod;
        JsonObject lastParams;
        CompletableFuture<JsonElement> nextResponse = new CompletableFuture<>();

        @Override
        public CompletableFuture<JsonElement> sendRequest(String method, JsonObject params) {
            this.lastMethod = method;
            this.lastParams = params;
            return nextResponse;
        }
    }

    @Test
    void modelChangeRoutesThroughConfigOptionAndAppliesEcho() {
        StubTransport transport = new StubTransport();
        OpenCodeClient client = new OpenCodeClient(mock(Project.class), transport);

        // Echo of session/set_config_option(model): model switched to m-b AND
        // the effort option reset to the new model's default (cross-effect).
        String echo = "{\"configOptions\":[" +
            "{\"id\":\"model\",\"name\":\"Model\",\"category\":\"model\",\"type\":\"select\"," +
            "\"currentValue\":\"m-b\",\"options\":[{\"value\":\"m-a\",\"name\":\"A\"},{\"value\":\"m-b\",\"name\":\"B\"}]}," +
            "{\"id\":\"effort\",\"name\":\"Effort\",\"description\":\"Available effort levels for this model\"," +
            "\"category\":\"thought_level\",\"type\":\"select\",\"currentValue\":\"default\"," +
            "\"options\":[{\"value\":\"low\",\"name\":\"Low\"},{\"value\":\"medium\",\"name\":\"Medium\"}," +
            "{\"value\":\"high\",\"name\":\"High\"},{\"value\":\"default\",\"name\":\"Default\"}]}" +
            "]}";
        transport.nextResponse.complete(JsonParser.parseString(echo).getAsJsonObject());

        client.setModel("ses-1", "m-b");

        assertEquals("session/set_config_option", transport.lastMethod);
        assertEquals("ses-1", transport.lastParams.get("sessionId").getAsString());
        assertEquals("model", transport.lastParams.get("configId").getAsString());
        assertEquals("m-b", transport.lastParams.get("value").getAsString());

        // The echoed state (including the effort reset) reached the option state
        // the session options menu reads: initialValue is the agent-reported
        // current value shown when the user has no stored pick.
        var effort = client.listSessionOptions().stream()
            .filter(o -> o.key().equals("effort"))
            .findFirst().orElse(null);
        assertNotNull(effort, "effort option must be listed after the echo");
        assertEquals("default", effort.initialValue(),
            "model switch must reset effort per the echoed cross-effect");
        assertTrue(effort.values().containsAll(java.util.List.of("low", "medium", "high", "default")));
    }
}
