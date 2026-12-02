package com.github.catatafishen.agentbridge.session;

import com.github.catatafishen.agentbridge.bridge.SessionOption;
import com.github.catatafishen.agentbridge.client.AbstractClient;
import com.github.catatafishen.agentbridge.services.AgentUiSettings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("ModelSessionOptions")
class ModelSessionOptionsTest {

    private static final String SESSION = "s1";
    private static final String FAST = "p/fast";
    private static final String STRONG = "p/strong";

    /** Effort as Claude CLI offers it: the empty value is the agent's default. */
    private static final SessionOption EFFORT =
        SessionOption.perModel("effort", "Effort", List.of("", "low", "high", "max"), null);
    private static final SessionOption MODE = new SessionOption("mode", "Mode", List.of("build", "plan"));

    private final Map<String, String> inEffect = new HashMap<>();
    private final Map<String, String> perModel = new HashMap<>();
    private final AgentUiSettings settings = mock(AgentUiSettings.class);
    private final AbstractClient client = mock(AbstractClient.class);

    @BeforeEach
    void backSettingsWithMaps() {
        when(settings.getSessionOptionValue(anyString()))
            .thenAnswer(call -> inEffect.getOrDefault(call.<String>getArgument(0), ""));
        doAnswer(call -> inEffect.put(call.getArgument(0), call.getArgument(1)))
            .when(settings).setSessionOptionValue(anyString(), anyString());
        when(settings.getModelSessionOptionValue(anyString(), anyString()))
            .thenAnswer(call -> perModel.get(call.getArgument(0) + "@" + call.getArgument(1)));
        doAnswer(call -> perModel.put(call.getArgument(0) + "@" + call.getArgument(1), call.getArgument(2)))
            .when(settings).setModelSessionOptionValue(anyString(), anyString(), anyString());
    }

    /** Effort as OpenCode reports it: its own levels, and the level the session runs. */
    private static SessionOption reportedEffort(List<String> levels, String current) {
        return new SessionOption("effort", "Effort", levels, null, current, true);
    }

    @Test
    @DisplayName("a model's own pick wins over the value in effect")
    void ownPickWins() {
        perModel.put("effort@" + STRONG, "max");
        inEffect.put("effort", "low");

        assertEquals("max", ModelSessionOptions.valueFor(EFFORT, STRONG, settings));
    }

    @Test
    @DisplayName("a model never set starts from the value in effect, as after an upgrade from one saved value")
    void modelNeverSetStartsFromValueInEffect() {
        inEffect.put("effort", "high");

        assertEquals("high", ModelSessionOptions.valueFor(EFFORT, FAST, settings));
    }

    @Test
    @DisplayName("the agent's default picked on purpose on a model is kept, not replaced by the value in effect")
    void defaultPickedOnPurposeIsKept() {
        perModel.put("effort@" + FAST, "");
        inEffect.put("effort", "high");

        assertEquals("", ModelSessionOptions.valueFor(EFFORT, FAST, settings));
    }

    @Test
    @DisplayName("an own pick the model no longer offers gives way to the value in effect")
    void ownPickNoLongerOfferedGivesWay() {
        SessionOption option = reportedEffort(List.of("default", "low", "high"), "default");

        assertEquals("high", ModelSessionOptions.pick(option, "xhigh", "high"));
    }

    @Test
    @DisplayName("a model that offers neither value gets nothing: the agent's default")
    void neitherOfferedGivesNothing() {
        SessionOption option = reportedEffort(List.of("default", "low", "medium"), "default");

        assertNull(ModelSessionOptions.pick(option, "max", "high"));
    }

    @Test
    @DisplayName("an option that does not depend on the model keeps its per-agent value; empty means none")
    void otherOptionsStayPerAgent() {
        perModel.put("mode@" + FAST, "build");
        inEffect.put("mode", "plan");

        assertEquals("plan", ModelSessionOptions.valueFor(MODE, FAST, settings));
        inEffect.put("mode", "");
        assertNull(ModelSessionOptions.valueFor(MODE, FAST, settings));
    }

    @Test
    @DisplayName("without a known model the per-agent value is used")
    void withoutModelThePerAgentValueIsUsed() {
        inEffect.put("effort", "low");

        assertEquals("low", ModelSessionOptions.valueFor(EFFORT, null, settings));
        assertEquals("low", ModelSessionOptions.valueFor(EFFORT, "", settings));
    }

    @Test
    @DisplayName("a pick is saved for the model and as the value in effect; other options only per agent")
    void rememberSavesPerModelOnlyForModelOptions() {
        ModelSessionOptions.remember(EFFORT, STRONG, "max", settings);
        ModelSessionOptions.remember(MODE, STRONG, "plan", settings);

        assertEquals(Map.of("effort@" + STRONG, "max"), perModel);
        assertEquals(Map.of("effort", "max", "mode", "plan"), inEffect);
    }

    @Test
    @DisplayName("a switch sends the new model's own value and makes it the value in effect")
    void switchSendsTheModelsOwnValue() {
        perModel.put("effort@" + FAST, "low");
        inEffect.put("effort", "max");
        when(client.listSessionOptions()).thenReturn(List.of(EFFORT, MODE));

        ModelSessionOptions.applyAfterModelSwitch(client, SESSION, FAST, settings);

        verify(client).setSessionOption(SESSION, "effort", "low");
        verify(client, never()).setSessionOption(SESSION, "mode", "plan");
        assertEquals("low", inEffect.get("effort"));
    }

    @Test
    @DisplayName("a switch to a model the agent reset sends the value in effect again")
    void switchRestoresAfterTheAgentReset() {
        inEffect.put("effort", "high");
        when(client.listSessionOptions()).thenReturn(List.of(reportedEffort(List.of("default", "high"), "default")));

        ModelSessionOptions.applyAfterModelSwitch(client, SESSION, STRONG, settings);

        verify(client).setSessionOption(SESSION, "effort", "high");
    }

    @Test
    @DisplayName("a value the agent already reports is not sent again")
    void valueAlreadyReportedIsNotSent() {
        inEffect.put("effort", "high");
        when(client.listSessionOptions()).thenReturn(List.of(reportedEffort(List.of("default", "high"), "high")));

        ModelSessionOptions.applyAfterModelSwitch(client, SESSION, STRONG, settings);

        verify(client, never()).setSessionOption(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("a model that offers no saved value gets nothing, and the value in effect waits for the next model")
    void unofferedValueWaitsForTheNextModel() {
        inEffect.put("effort", "max");
        when(client.listSessionOptions()).thenReturn(List.of(reportedEffort(List.of("default", "low"), "default")));

        ModelSessionOptions.applyAfterModelSwitch(client, SESSION, FAST, settings);

        verify(client, never()).setSessionOption(anyString(), anyString(), anyString());
        assertEquals("max", inEffect.get("effort"));
    }

    @Test
    @DisplayName("a rejected option does not stop the others and is not made the value in effect")
    void rejectedOptionDoesNotStopTheOthers() {
        SessionOption level = SessionOption.perModel("level", "Level", List.of("a", "b"), null);
        inEffect.put("effort", "high");
        inEffect.put("level", "b");
        when(client.listSessionOptions()).thenReturn(List.of(EFFORT, level));
        doThrow(new IllegalStateException("rejected")).when(client).setSessionOption(SESSION, "effort", "high");
        perModel.put("level@" + FAST, "a");

        ModelSessionOptions.applyAfterModelSwitch(client, SESSION, FAST, settings);

        verify(client).setSessionOption(SESSION, "level", "a");
        assertEquals(Map.of("effort", "high", "level", "a"), inEffect);
    }

    @Test
    @DisplayName("options the client cannot list leave everything as it was")
    void unlistableOptionsChangeNothing() {
        inEffect.put("effort", "high");
        when(client.listSessionOptions()).thenThrow(new IllegalStateException("not connected"));

        ModelSessionOptions.applyAfterModelSwitch(client, SESSION, FAST, settings);

        verify(client, never()).setSessionOption(anyString(), anyString(), anyString());
        assertEquals(Map.of("effort", "high"), inEffect);
    }

    @Test
    @DisplayName("only options that depend on the model are marked applied")
    void markAppliedOnlyForModelOptions() {
        ModelSessionOptions.markApplied(EFFORT, "low", settings);
        ModelSessionOptions.markApplied(MODE, "plan", settings);

        assertEquals(Map.of("effort", "low"), inEffect);
    }
}
