package com.github.catatafishen.agentbridge.launch;

import com.github.catatafishen.agentbridge.services.AgentProfileManager;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.openapi.util.SystemInfo;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.VisibleForTesting;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Application-level launch environment settings: the user's wrapper definitions and which
 * environment each agent runs in. Application level because both describe this machine, not a
 * project. An agent without a stored selection runs on this machine.
 *
 * <p>Replaces the per-agent {@code agentbridge.sandbox.<agentId>.enabled} toggles, which are
 * migrated once on first load.</p>
 */
@Service(Service.Level.APP)
@State(name = "AgentBridgeLaunchEnvironments", storages = @Storage("agentbridgeLaunchEnvironments.xml"))
public final class LaunchEnvironmentSettings
    implements PersistentStateComponent<LaunchEnvironmentSettings.PersistedState> {

    /** Agents whose bwrap toggle is migrated. Koog runs in the IDE and never had one. */
    @VisibleForTesting
    static final List<String> LEGACY_SANDBOX_AGENT_IDS = List.of(
        AgentProfileManager.COPILOT_PROFILE_ID, AgentProfileManager.OPENCODE_PROFILE_ID,
        AgentProfileManager.CLAUDE_CLI_PROFILE_ID, AgentProfileManager.JUNIE_PROFILE_ID,
        AgentProfileManager.KIRO_PROFILE_ID, AgentProfileManager.CODEX_PROFILE_ID,
        AgentProfileManager.HERMES_PROFILE_ID, AgentProfileManager.VIBE_PROFILE_ID,
        AgentProfileManager.GOOSE_PROFILE_ID);

    private static final String LEGACY_SANDBOX_KEY = "agentbridge.sandbox.%s.enabled";

    /** Root state serialised to {@code agentbridgeLaunchEnvironments.xml}. */
    public static class PersistedState {
        public List<WrapperDefinition> wrappers = new ArrayList<>(); // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.
        /** agentId → environment id; agents running on this machine are absent. */
        public Map<String, String> selections = new LinkedHashMap<>(); // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.
        public boolean legacySandboxMigrated; // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.
    }

    private PersistedState state = new PersistedState();

    @NotNull
    public static LaunchEnvironmentSettings getInstance() {
        return ApplicationManager.getApplication().getService(LaunchEnvironmentSettings.class);
    }

    @Override
    public synchronized @NotNull PersistedState getState() {
        return state;
    }

    @Override
    public synchronized void loadState(@NotNull PersistedState loaded) {
        state = loaded;
        migrateLegacySandboxToggles();
    }

    @Override
    public synchronized void noStateLoaded() {
        migrateLegacySandboxToggles();
    }

    /** The id of the environment {@code agentId} runs in; {@link HostEnvironment#HOST_ID} by default. */
    @NotNull
    public synchronized String getSelectedId(@NotNull String agentId) {
        return state.selections.getOrDefault(agentId, HostEnvironment.HOST_ID);
    }

    public synchronized void setSelectedId(@NotNull String agentId, @NotNull String environmentId) {
        if (HostEnvironment.HOST_ID.equals(environmentId)) {
            state.selections.remove(agentId);
        } else {
            state.selections.put(agentId, environmentId);
        }
    }

    /** Copies of the stored wrapper definitions, in display order. */
    @NotNull
    public synchronized List<WrapperDefinition> getWrappers() {
        return state.wrappers.stream().map(WrapperDefinition::copy).toList();
    }

    /**
     * Replaces the wrapper definitions. Agents whose selected wrapper is no longer present are moved
     * back to this machine.
     *
     * @return the ids of the agents that were moved
     */
    @NotNull
    public synchronized List<String> setWrappers(@NotNull List<WrapperDefinition> wrappers) {
        state.wrappers = wrappers.stream().map(WrapperDefinition::copy).collect(Collectors.toCollection(ArrayList::new));
        Set<String> ids = state.wrappers.stream().map(w -> w.id).collect(Collectors.toSet());
        return dropSelectionsNotIn(state.selections, ids);
    }

    /** Agent ids whose selection is {@code environmentId}. */
    @NotNull
    public synchronized List<String> agentsUsing(@NotNull String environmentId) {
        return state.selections.entrySet().stream()
            .filter(e -> e.getValue().equals(environmentId))
            .map(Map.Entry::getKey)
            .toList();
    }

    private void migrateLegacySandboxToggles() {
        if (state.legacySandboxMigrated) return;
        PropertiesComponent properties = PropertiesComponent.getInstance();
        migrateLegacySandbox(state, id -> properties.getBoolean(LEGACY_SANDBOX_KEY.formatted(id), false),
            SystemInfo.isLinux);
        for (String agentId : LEGACY_SANDBOX_AGENT_IDS) {
            properties.unsetValue(LEGACY_SANDBOX_KEY.formatted(agentId));
        }
    }

    /**
     * Moves agents whose old bwrap toggle was on to the Bubblewrap environment. On other systems the
     * toggle never had an effect, so those agents stay on this machine.
     */
    @VisibleForTesting
    static void migrateLegacySandbox(@NotNull PersistedState target,
                                     @NotNull Predicate<String> legacyEnabled,
                                     boolean isLinux) {
        if (isLinux) {
            for (String agentId : LEGACY_SANDBOX_AGENT_IDS) {
                if (legacyEnabled.test(agentId) && !target.selections.containsKey(agentId)) {
                    target.selections.put(agentId, BwrapEnvironment.BWRAP_ID);
                }
            }
        }
        target.legacySandboxMigrated = true;
    }

    /**
     * Removes selections of wrappers that are not in {@code wrapperIds}. Built-in environments are kept.
     *
     * @return the ids of the agents whose selection was removed
     */
    @VisibleForTesting
    static List<String> dropSelectionsNotIn(@NotNull Map<String, String> selections, @NotNull Set<String> wrapperIds) {
        List<String> moved = new ArrayList<>();
        selections.entrySet().removeIf(entry -> {
            String id = entry.getValue();
            boolean builtIn = HostEnvironment.HOST_ID.equals(id) || BwrapEnvironment.BWRAP_ID.equals(id);
            if (builtIn || wrapperIds.contains(id)) return false;
            moved.add(entry.getKey());
            return true;
        });
        return moved;
    }
}
