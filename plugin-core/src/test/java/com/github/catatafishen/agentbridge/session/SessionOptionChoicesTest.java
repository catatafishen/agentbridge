package com.github.catatafishen.agentbridge.session;

import com.github.catatafishen.agentbridge.bridge.SessionOption;
import com.github.catatafishen.agentbridge.services.AgentUiSettings;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SessionOptionChoicesTest {

    private static final SessionOption EFFORT = SessionOption.perModel("effort", "Effort",
        List.of("", "low", "high"), null);
    private static final SessionOption AGENT = new SessionOption(SessionOptionChoices.AGENT_KEY, "Agent",
        List.of("", "explore"));
    private static final SessionOption MODE = new SessionOption("mode", "Mode", List.of("ask", "plan"), null,
        "plan");

    private final AgentUiSettings settings = mock(AgentUiSettings.class);

    @Test
    void theValueInEffectIsTheModelsOwnPick() {
        when(settings.getSessionOptionValue("effort")).thenReturn("low");
        when(settings.getModelSessionOptionValue("effort", "m1")).thenReturn("high");
        assertEquals("high", SessionOptionChoices.choices(List.of(EFFORT), "m1", settings).getFirst().current());
    }

    @Test
    void theValueTheAgentReportsWinsOverTheSavedPick() {
        when(settings.getSessionOptionValue("mode")).thenReturn("ask");
        assertEquals("plan", SessionOptionChoices.choices(List.of(MODE), null, settings).getFirst().current());
    }

    @Test
    void withNothingSavedTheAgentsDefaultIsInEffect() {
        when(settings.getSessionOptionValue(anyString())).thenReturn("");
        assertEquals("", SessionOptionChoices.choices(List.of(EFFORT), null, settings).getFirst().current());
    }

    @Test
    void aPickIsSavedForTheAgentAndTheModel() {
        SessionOptionChoices.remember(EFFORT, "m1", "high", settings);
        verify(settings).setSessionOptionValue("effort", "high");
        verify(settings).setModelSessionOptionValue("effort", "m1", "high");
        verify(settings, never()).setSelectedAgent(anyString());
    }

    @Test
    void pickingTheAgentOptionAlsoSelectsThatAgent() {
        SessionOptionChoices.remember(AGENT, "m1", "explore", settings);
        verify(settings).setSessionOptionValue(SessionOptionChoices.AGENT_KEY, "explore");
        verify(settings).setSelectedAgent("explore");
    }
}
