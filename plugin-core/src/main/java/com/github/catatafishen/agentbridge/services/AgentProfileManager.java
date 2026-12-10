package com.github.catatafishen.agentbridge.services;

import com.github.catatafishen.agentbridge.bridge.TransportType;
import com.github.catatafishen.agentbridge.client.acp.CopilotClient;
import com.github.catatafishen.agentbridge.client.acp.GooseClient;
import com.github.catatafishen.agentbridge.client.koog.KoogSupport;
import com.github.catatafishen.agentbridge.client.acp.HermesClient;
import com.github.catatafishen.agentbridge.client.acp.VibeClient;
import com.github.catatafishen.agentbridge.client.claude.ClaudeClient;
import com.github.catatafishen.agentbridge.client.codex.CodexClient;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.util.SystemProperties;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Manages all built-in agent profiles with delta persistence.
 *
 * <p>On startup, profiles are built from hardcoded defaults.  Any user
 * customisations (binary path, custom models, instructions file) that were
 * saved in a previous session are then overlaid.  This ensures new defaults
 * from plugin updates take effect for fields the user has not touched.</p>
 *
 * <p>Thread-safe: all public reads are synchronized on this instance.</p>
 */
@Service(Service.Level.APP)
@State(name = "AgentProfileOverrides", storages = @Storage("ideAgentProfiles.xml"))
public final class AgentProfileManager implements PersistentStateComponent<AgentProfileManager.PersistedState> {

    public static final String COPILOT_PROFILE_ID = "copilot";
    public static final String OPENCODE_PROFILE_ID = "opencode";
    public static final String CLAUDE_CLI_PROFILE_ID = ClaudeClient.PROFILE_ID;
    public static final String JUNIE_PROFILE_ID = "junie";
    public static final String KIRO_PROFILE_ID = "kiro";
    public static final String CODEX_PROFILE_ID = CodexClient.PROFILE_ID;
    public static final String HERMES_PROFILE_ID = HermesClient.AGENT_ID;
    public static final String VIBE_PROFILE_ID = VibeClient.AGENT_ID;
    public static final String GOOSE_PROFILE_ID = GooseClient.AGENT_ID;
    public static final String KOOG_PROFILE_ID = KoogSupport.AGENT_ID;

    private final Map<String, AgentProfile> profiles = new LinkedHashMap<>();
    private PersistedState persistedState = new PersistedState();

    public AgentProfileManager() {
        ensureDefaults();
    }

    @NotNull
    public static AgentProfileManager getInstance() {
        return ApplicationManager.getApplication().getService(AgentProfileManager.class);
    }

    // ── Persistence ────────────────────────────────────────────────

    /**
     * User-customisable fields for a single profile.
     *
     * <p>Only fields that users can change through Settings UI are persisted.
     * All other profile fields are always rebuilt from hardcoded defaults so
     * that plugin updates can modify them freely.</p>
     */
    public static class ProfileOverride {
        public String profileId = ""; // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.
        public String customBinaryPath = ""; // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.
        public String prependInstructionsTo = ""; // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.
        public List<String> customCliModels = new ArrayList<>(); // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.
        public boolean stripNonEssentialPath; // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.
        public String excludedBuiltInTools = ""; // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.
        public String extraCliArgs = ""; // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.
        // TECH DEBT: first agent-specific field in this otherwise-generic delta struct. If a SECOND
        // agent ever needs a persisted variant/backend setting (e.g. a Codex mode or Claude
        // backend), do NOT add another named field here — replace this with a generic
        // Map<String,String> agentSettings (keyed e.g. "kiroAgentEngine" -> "v3") so toDelta/
        // applyOverride/hasUserData handle all agent-specific settings through one code path.
        // Rule of three: refactor to the abstraction on the second occurrence, not this first one.
        public String kiroAgentEngine = ""; // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.
    }

    /**
     * Root state object serialised to {@code ideAgentProfiles.xml}.
     */
    public static class PersistedState {
        public List<ProfileOverride> overrides = new ArrayList<>(); // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.
    }

    @Override
    public @NotNull PersistedState getState() {
        snapshotOverrides();
        return persistedState;
    }

    @Override
    public void loadState(@NotNull PersistedState state) {
        this.persistedState = state;
        migrateFromPropertiesComponent();
        applyOverrides();
    }

    /**
     * Captures current user-customisable values from in-memory profiles into
     * {@link #persistedState} so they survive a restart.  Only fields that
     * differ from the hardcoded default are persisted, so plugin updates can
     * change defaults without being overridden by stale saved data.
     */
    private synchronized void snapshotOverrides() {
        persistedState.overrides.clear();
        for (AgentProfile profile : profiles.values()) {
            AgentProfile defaults = createDefaultProfile(profile.getId());
            if (defaults == null) continue;
            ProfileOverride o = toDelta(profile, defaults);
            if (hasUserData(o)) {
                persistedState.overrides.add(o);
            }
        }
    }

    /**
     * Overlays previously persisted user customisations onto the in-memory
     * profiles that were already built from hardcoded defaults.
     */
    private synchronized void applyOverrides() {
        for (ProfileOverride o : persistedState.overrides) {
            AgentProfile profile = profiles.get(o.profileId);
            if (profile != null) {
                applyOverride(profile, o);
            }
        }
    }

    /**
     * Applies a single persisted override onto an in-memory profile. Extracted from
     * {@link #applyOverrides()} to keep that method's cognitive complexity low — each
     * field check here is independent and unnested.
     */
    private static void applyOverride(AgentProfile profile, ProfileOverride o) {
        if (isSet(o.customBinaryPath)) {
            profile.setCustomBinaryPath(o.customBinaryPath);
        }
        if (isSet(o.prependInstructionsTo)) {
            profile.setPrependInstructionsTo(o.prependInstructionsTo);
        }
        if (o.customCliModels != null && !o.customCliModels.isEmpty()) {
            profile.setCustomCliModels(new ArrayList<>(o.customCliModels));
        }
        if (o.stripNonEssentialPath) {
            profile.setStripNonEssentialPath(true);
        }
        if (isSet(o.excludedBuiltInTools)) {
            profile.setExcludedBuiltInTools(o.excludedBuiltInTools);
        }
        if (isSet(o.extraCliArgs)) {
            profile.setExtraCliArgs(o.extraCliArgs);
        }
        if (isSet(o.kiroAgentEngine)) {
            profile.setKiroAgentEngine(o.kiroAgentEngine);
        }
    }

    private static boolean isSet(@Nullable String s) {
        return s != null && !s.isEmpty();
    }

    private static ProfileOverride toDelta(AgentProfile current, AgentProfile defaults) {
        ProfileOverride o = new ProfileOverride();
        o.profileId = current.getId();
        String cbp = nullToEmpty(current.getCustomBinaryPath());
        o.customBinaryPath = cbp.equals(nullToEmpty(defaults.getCustomBinaryPath())) ? "" : cbp;
        String pit = nullToEmpty(current.getPrependInstructionsTo());
        o.prependInstructionsTo = pit.equals(nullToEmpty(defaults.getPrependInstructionsTo())) ? "" : pit;
        List<String> models = current.getCustomCliModels();
        o.customCliModels = models.equals(defaults.getCustomCliModels()) ? new ArrayList<>() : new ArrayList<>(models);
        o.stripNonEssentialPath = current.isStripNonEssentialPath() != defaults.isStripNonEssentialPath()
            && current.isStripNonEssentialPath();
        String ebt = current.getExcludedBuiltInTools();
        o.excludedBuiltInTools = ebt.equals(defaults.getExcludedBuiltInTools()) ? "" : ebt;
        String eca = current.getExtraCliArgs();
        o.extraCliArgs = eca.equals(defaults.getExtraCliArgs()) ? "" : eca;
        String kae = current.getKiroAgentEngine();
        o.kiroAgentEngine = kae.equals(defaults.getKiroAgentEngine()) ? "" : kae;
        return o;
    }

    private static boolean hasUserData(ProfileOverride o) {
        return !o.customBinaryPath.isEmpty()
            || !o.prependInstructionsTo.isEmpty()
            || !o.customCliModels.isEmpty()
            || o.stripNonEssentialPath
            || !o.excludedBuiltInTools.isEmpty()
            || !o.extraCliArgs.isEmpty()
            || !o.kiroAgentEngine.isEmpty();
    }

    private static String nullToEmpty(@Nullable String s) {
        return s == null ? "" : s;
    }

    /**
     * Returns the user-configured binary path for the given agent, or {@code null}
     * if not set (auto-detect will be used instead).  This is the single source of
     * truth for all agents — both ACP and profile-based.
     */
    @Nullable
    public synchronized String loadBinaryPath(@NotNull String agentId) {
        ensureDefaults();
        AgentProfile profile = profiles.get(agentId);
        if (profile == null) return null;
        String path = profile.getCustomBinaryPath();
        return path.isEmpty() ? null : path;
    }

    /**
     * Persists a custom binary path for the given agent.
     * Pass {@code null} or blank to clear the override and use auto-detection.
     */
    public synchronized void saveBinaryPath(@NotNull String agentId, @Nullable String path) {
        ensureDefaults();
        AgentProfile profile = profiles.get(agentId);
        if (profile == null) return;
        profile.setCustomBinaryPath(path != null ? path.trim() : "");
    }

    /**
     * Returns the user-configured extra CLI arguments for the given agent, or an empty string
     * if not set. Use {@link AgentProfile#parsedExtraCliArgs()} on the returned profile to get
     * the tokenized list; this method returns the raw text for binding to a UI text field.
     */
    @NotNull
    public synchronized String loadExtraCliArgs(@NotNull String agentId) {
        ensureDefaults();
        AgentProfile profile = profiles.get(agentId);
        return profile != null ? profile.getExtraCliArgs() : "";
    }

    /**
     * Persists extra CLI arguments for the given agent.
     * Pass {@code null} or blank to clear the override (no extra args).
     */
    public synchronized void saveExtraCliArgs(@NotNull String agentId, @Nullable String args) {
        ensureDefaults();
        AgentProfile profile = profiles.get(agentId);
        if (profile == null) return;
        profile.setExtraCliArgs(args != null ? args.trim() : "");
    }

    /**
     * Returns the Kiro agent engine version: {@code "v2"} (default) or {@code "v3"}.
     */
    @NotNull
    public synchronized String loadKiroAgentEngine() {
        ensureDefaults();
        AgentProfile profile = profiles.get(KIRO_PROFILE_ID);
        return profile != null ? profile.getKiroAgentEngine() : "v2";
    }

    /**
     * Persists the Kiro agent engine version. Pass {@code "v2"} or {@code "v3"}.
     */
    public synchronized void saveKiroAgentEngine(@NotNull String engine) {
        ensureDefaults();
        AgentProfile profile = profiles.get(KIRO_PROFILE_ID);
        if (profile == null) return;
        profile.setKiroAgentEngine(engine);
    }

    /**
     * One-time migration: reads binary paths stored in the legacy
     * {@code PropertiesComponent} keys ({@code agentbridge.<id>.customBinary})
     * and copies them into the corresponding {@link AgentProfile}.
     * Called once during {@link #loadState} before applying XML overrides,
     * so that XML-persisted values (if any) win over legacy values.
     */
    private void migrateFromPropertiesComponent() {
        if (ApplicationManager.getApplication() == null) return;
        var props = com.intellij.ide.util.PropertiesComponent.getInstance();
        for (String id : List.of(COPILOT_PROFILE_ID, OPENCODE_PROFILE_ID,
            JUNIE_PROFILE_ID, KIRO_PROFILE_ID, CODEX_PROFILE_ID)) {
            String key = "agentbridge." + id + ".customBinary";
            String legacy = props.getValue(key, "").trim();
            if (legacy.isEmpty()) continue;
            AgentProfile profile = profiles.get(id);
            if (profile != null && profile.getCustomBinaryPath().isEmpty()) {
                profile.setCustomBinaryPath(legacy);
            }
            props.unsetValue(key);
        }
    }

    // ── Public API ─────────────────────────────────────────────────

    @NotNull
    public synchronized List<AgentProfile> getAllProfiles() {
        ensureDefaults();
        return new ArrayList<>(profiles.values());
    }

    @Nullable
    public synchronized AgentProfile getProfile(@NotNull String id) {
        ensureDefaults();
        return profiles.get(id);
    }

    // ── Defaults ───────────────────────────────────────────────────

    private void ensureDefaults() {
        for (String id : List.of(COPILOT_PROFILE_ID, OPENCODE_PROFILE_ID,
            CLAUDE_CLI_PROFILE_ID, JUNIE_PROFILE_ID, KIRO_PROFILE_ID, CODEX_PROFILE_ID,
            HERMES_PROFILE_ID, VIBE_PROFILE_ID, GOOSE_PROFILE_ID)) {
            if (!profiles.containsKey(id)) {
                AgentProfile profile = createDefaultProfile(id);
                if (profile != null) profiles.put(id, profile);
            }
        }
        // The Koog agent only exists on IDEs whose Kotlin runtime can run it (see KoogSupport). Also drop a
        // persisted profile, so an IDE downgrade does not leave an agent that cannot start.
        if (KoogSupport.isSupported()) {
            profiles.computeIfAbsent(KOOG_PROFILE_ID, id -> buildKoogProfile());
        } else {
            profiles.remove(KOOG_PROFILE_ID);
        }
    }

    @Nullable
    private AgentProfile createDefaultProfile(@NotNull String id) {
        return switch (id) {
            case COPILOT_PROFILE_ID -> buildCopilotProfile();
            case OPENCODE_PROFILE_ID -> buildOpenCodeProfile();
            case CLAUDE_CLI_PROFILE_ID -> ClaudeClient.createDefaultProfile();
            case JUNIE_PROFILE_ID -> buildJunieProfile();
            case KIRO_PROFILE_ID -> buildKiroProfile();
            case CODEX_PROFILE_ID -> CodexClient.createDefaultProfile();
            case HERMES_PROFILE_ID -> buildHermesProfile();
            case VIBE_PROFILE_ID -> buildVibeProfile();
            case GOOSE_PROFILE_ID -> buildGooseProfile();
            default -> null;
        };
    }

    /**
     * Creates the default Copilot profile. Public for use in tests.
     */
    @NotNull
    public static AgentProfile createDefaultCopilotProfile() {
        return buildCopilotProfile();
    }

    private static AgentProfile buildCopilotProfile() {
        AgentProfile p = new AgentProfile();
        p.setId(COPILOT_PROFILE_ID);
        p.setDisplayName("GitHub Copilot");
        p.setBuiltIn(true);
        p.setBinaryName(COPILOT_PROFILE_ID);
        p.setAlternateNames(List.of("copilot-cli"));
        p.setInstallHint("Install with: npm install -g @github/copilot-cli");
        p.setInstallUrl("https://github.com/github/copilot-cli#installation");
        p.setSupportsOAuthSignIn(true);
        p.setPrependInstructionsTo(".github/copilot-instructions.md");
        p.setStripNonEssentialPath(true);
        p.setExcludedBuiltInTools(CopilotClient.DEFAULT_EXCLUDED_BUILT_IN_TOOLS);
        return p;
    }

    private static AgentProfile buildJunieProfile() {
        AgentProfile p = new AgentProfile();
        p.setId(JUNIE_PROFILE_ID);
        p.setDisplayName("Junie");
        p.setBuiltIn(true);
        p.setTransportType(TransportType.ACP);
        p.setBinaryName(JUNIE_PROFILE_ID);
        p.setInstallHint("Install from junie.jetbrains.com and run 'junie' to authenticate.");
        p.setInstallUrl("https://junie.jetbrains.com/docs/junie-cli.html");
        p.setSendResourceReferences(false);
        return p;
    }

    private static AgentProfile buildKiroProfile() {
        AgentProfile p = new AgentProfile();
        p.setId(KIRO_PROFILE_ID);
        p.setDisplayName("Kiro");
        p.setBuiltIn(true);
        p.setTransportType(TransportType.ACP);
        p.setBinaryName("kiro-cli");
        p.setAlternateNames(List.of("kiro"));
        p.setInstallHint("Install Kiro CLI and ensure it's available on your PATH.");
        p.setInstallUrl("https://kiro.dev/docs/cli/acp/");
        p.setAgentsDirectory(SystemProperties.getUserHome() + "/.kiro/agents");
        p.setBundledAgentFiles(List.of("kiro-intellij-explore.json", "kiro-intellij-task.json"));
        return p;
    }

    private static AgentProfile buildOpenCodeProfile() {
        AgentProfile p = new AgentProfile();
        p.setId(OPENCODE_PROFILE_ID);
        p.setDisplayName("OpenCode");
        p.setBuiltIn(true);
        p.setTransportType(TransportType.ACP);
        p.setBinaryName(OPENCODE_PROFILE_ID);
        p.setInstallHint("Install with: npm i -g @opencode/cli");
        p.setInstallUrl("https://opencode.ai/docs");
        // 'opencode login' is not valid (treated as a directory); the CLI's command is 'auth login'.
        p.setTerminalSignInCommand("opencode auth login");
        return p;
    }

    private static AgentProfile buildHermesProfile() {
        AgentProfile p = new AgentProfile();
        p.setId(HERMES_PROFILE_ID);
        p.setDisplayName("Hermes Agent");
        p.setBuiltIn(true);
        p.setTransportType(TransportType.ACP);
        p.setBinaryName("hermes");
        p.setInstallHint("See install instructions at https://github.com/NousResearch/hermes-agent#installation");
        p.setInstallUrl("https://github.com/NousResearch/hermes-agent");
        return p;
    }

    private static AgentProfile buildVibeProfile() {
        AgentProfile p = new AgentProfile();
        p.setId(VIBE_PROFILE_ID);
        p.setDisplayName("Mistral Vibe");
        p.setBuiltIn(true);
        p.setTransportType(TransportType.ACP);
        p.setBinaryName("vibe-acp");
        p.setAlternateNames(List.of("vibe"));
        p.setInstallHint("Install with: pip install mistral-vibe (requires Python 3.12+)");
        p.setInstallUrl("https://docs.mistral.ai/vibe/code/cli/install-setup");
        return p;
    }

    private static AgentProfile buildKoogProfile() {
        AgentProfile p = new AgentProfile();
        p.setId(KOOG_PROFILE_ID);
        p.setDisplayName("Built-in Agent (Koog)");
        p.setBuiltIn(true);
        p.setExperimental(true);
        p.setTransportType(TransportType.IN_PROCESS);
        p.setInstallHint("No installation needed. Choose a provider under Settings → Tools → AgentBridge → Agents → Koog.");
        return p;
    }

    private static AgentProfile buildGooseProfile() {
        AgentProfile p = new AgentProfile();
        p.setId(GOOSE_PROFILE_ID);
        p.setDisplayName("Goose");
        p.setBuiltIn(true);
        p.setTransportType(TransportType.ACP);
        p.setBinaryName("goose");
        p.setInstallHint("Install with: curl -fsSL https://github.com/aaif-goose/goose/releases/download/stable/download_cli.sh | bash");
        p.setInstallUrl("https://goose-docs.ai/docs/getting-started/installation");
        return p;
    }
}
