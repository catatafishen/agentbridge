package com.github.catatafishen.agentbridge.launch;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LaunchEnvironmentSettingsTest {

    @Test
    void legacyBwrapTogglesMoveThoseAgentsToTheBubblewrapEnvironmentOnLinux() {
        LaunchEnvironmentSettings.PersistedState state = new LaunchEnvironmentSettings.PersistedState();

        LaunchEnvironmentSettings.migrateLegacySandbox(state, "copilot"::equals, true);

        assertEquals(Map.of("copilot", BwrapEnvironment.BWRAP_ID), state.selections);
        assertTrue(state.legacySandboxMigrated);
    }

    @Test
    void legacyTogglesHadNoEffectElsewhereSoAgentsStayOnThisMachine() {
        LaunchEnvironmentSettings.PersistedState state = new LaunchEnvironmentSettings.PersistedState();

        LaunchEnvironmentSettings.migrateLegacySandbox(state, id -> true, false);

        assertEquals(Map.of(), state.selections);
        assertTrue(state.legacySandboxMigrated);
    }

    @Test
    void anExistingSelectionTakesPrecedenceOverTheLegacyToggle() {
        LaunchEnvironmentSettings.PersistedState state = new LaunchEnvironmentSettings.PersistedState();
        state.selections.put("copilot", "wrapper-1");

        LaunchEnvironmentSettings.migrateLegacySandbox(state, id -> true, true);

        assertEquals("wrapper-1", state.selections.get("copilot"));
        assertEquals(BwrapEnvironment.BWRAP_ID, state.selections.get("claude-cli"));
    }

    @Test
    void removingAWrapperMovesItsAgentsBackAndKeepsBuiltInSelections() {
        Map<String, String> selections = new LinkedHashMap<>();
        selections.put("claude-cli", "wrapper-gone");
        selections.put("codex", "wrapper-kept");
        selections.put("copilot", BwrapEnvironment.BWRAP_ID);

        List<String> moved = LaunchEnvironmentSettings.dropSelectionsNotIn(selections, Set.of("wrapper-kept"));

        assertEquals(List.of("claude-cli"), moved);
        assertEquals(Map.of("codex", "wrapper-kept", "copilot", BwrapEnvironment.BWRAP_ID), selections);
    }
}
