package com.github.catatafishen.agentbridge.bridge;

import com.github.catatafishen.agentbridge.client.ClientException;
import com.github.catatafishen.agentbridge.client.claude.BundledAgentDeployer;
import com.github.catatafishen.agentbridge.client.claude.InstructionsManager;
import com.github.catatafishen.agentbridge.sandbox.SandboxSettings;
import com.github.catatafishen.agentbridge.services.AgentProfile;
import com.github.catatafishen.agentbridge.services.GenericSettings;
import com.github.catatafishen.agentbridge.services.McpInjectionMethod;
import com.github.catatafishen.agentbridge.services.PermissionInjectionMethod;
import com.github.catatafishen.agentbridge.settings.BinaryDetector;
import com.github.catatafishen.agentbridge.settings.ProfileBinaryDetector;
import com.github.catatafishen.agentbridge.settings.StartupInstructionsSettings;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.util.SystemProperties;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Generic {@link AgentConfig} implementation driven entirely by an {@link AgentProfile}.
 * Primarily intended for custom agents that the end user might want to add manually.
 */
public class ProfileBasedAgentConfig implements AgentConfig {

    private static final Logger LOG = Logger.getInstance(ProfileBasedAgentConfig.class);

    private final AgentProfile profile;
    @Nullable
    private final Project project;
    private String resolvedBinaryPath;
    private JsonArray authMethods;

    public ProfileBasedAgentConfig(@NotNull AgentProfile profile) {
        this(profile, null);
    }

    public ProfileBasedAgentConfig(@NotNull AgentProfile profile, @Nullable Project project) {
        this.profile = profile;
        this.project = project;
    }

    public static ProfileBasedAgentConfig create(@NotNull AgentProfile profile, @Nullable Project project) {
        return new ProfileBasedAgentConfig(profile, project);
    }

    @Override
    public @NotNull String getDisplayName() {
        return profile.getDisplayName();
    }

    @Override
    public @NotNull String getNotificationGroupId() {
        return "AgentBridge Notifications";
    }

    @Override
    public void prepareForLaunch(@Nullable String projectBasePath) {
        String prependTarget = profile.getPrependInstructionsTo();
        if (prependTarget != null && !prependTarget.isEmpty()) {
            boolean sandboxEnabled = SandboxSettings.shouldSandbox(profile.getId());
            InstructionsManager.ensureInstructions(projectBasePath, prependTarget,
                profile.getAdditionalInstructions(), sandboxEnabled);
        }
        List<String> bundledAgents = profile.getBundledAgentFiles();
        if (!bundledAgents.isEmpty()) {
            String agentsDir = profile.getAgentsDirectory();
            if (agentsDir != null && !agentsDir.isEmpty()) {
                BundledAgentDeployer.ensureAgents(projectBasePath, agentsDir, bundledAgents);
            } else {
                BundledAgentDeployer.ensureAgents(projectBasePath, bundledAgents);
            }
        }
    }

    @Override
    public @NotNull String findAgentBinary() throws ClientException {
        // 1. User-provided custom path takes priority; validate it exists
        String customPath = profile.getCustomBinaryPath();
        if (!customPath.isEmpty()) {
            File custom = new File(customPath);
            if (custom.exists()) {
                resolvedBinaryPath = customPath;
                return customPath;
            }
            throw new ClientException(profile.getDisplayName() + " binary not found at: " + customPath,
                null, false);
        }

        // 2. Auto-detect primary binary name and alternates
        ProfileBinaryDetector detector =
            new ProfileBinaryDetector(profile);
        String binaryName = profile.getBinaryName();
        if (!binaryName.isEmpty()) {
            String found = detector.resolve(binaryName,
                profile.getAlternateNames().toArray(String[]::new));
            if (found != null) {
                resolvedBinaryPath = found;
                return found;
            }
        } else {
            // No primary name - try alternates only
            for (String altName : profile.getAlternateNames()) {
                String found = BinaryDetector.findBinaryPath(altName);
                if (found != null) {
                    resolvedBinaryPath = found;
                    return found;
                }
            }
        }

        String hint = profile.getInstallHint().isEmpty()
            ? "Ensure it is installed and available on your PATH."
            : profile.getInstallHint();
        throw new ClientException(profile.getDisplayName() + " CLI not found. " + hint, null, false);
    }

    @Override
    public void clearSavedModel() {
        getSettings().setSelectedModel("");
        LOG.info(profile.getDisplayName() + ": cleared saved model selection (rejected by CLI)");
    }

    @Override
    public @NotNull String getMcpConfigTemplate() {
        return profile.getMcpConfigTemplate();
    }

    /**
     * Configures environment variables for login/auth commands.
     *
     * <p>Now a no-op: agents use their standard home directories ({@code ~/.copilot/},
     * {@code ~/.claude/}) so no environment overrides are needed for authentication.</p>
     */
    public void configureLoginCommandEnvironment(@NotNull Map<String, String> environment, @Nullable String projectBasePath) {
        // No-op: all agents use standard home directories for authentication.
    }

    @Override
    public void parseInitializeResponse(@NotNull JsonObject result) {
        authMethods = result.has("authMethods") ? result.getAsJsonArray("authMethods") : null;
    }

    @Override
    public @Nullable String parseModelUsage(@Nullable JsonObject modelMeta) {
        return null;
    }

    @Override
    public @Nullable AuthMethod getAuthMethod() {
        return parseStandardAuthMethod(authMethods);
    }

    @Override
    public @Nullable String getAgentBinaryPath() {
        return resolvedBinaryPath;
    }

    @Override
    public @Nullable String getAgentsDirectory() {
        return profile.getAgentsDirectory();
    }

    @Override
    public @NotNull PermissionInjectionMethod getPermissionInjectionMethod() {
        return profile.getPermissionInjectionMethod();
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    @NotNull
    private GenericSettings getSettings() {
        return project != null ? new GenericSettings(profile.getId(), project) : new GenericSettings(profile.getId());
    }

    @Override
    @Nullable
    public String getSessionInstructions() {
        // If this profile uses file-prepend (e.g. Copilot → .github/copilot-instructions.md,
        // Claude → CLAUDE.md), skip session/message injection — those agents ignore it.
        String prependTarget = profile.getPrependInstructionsTo();
        if (prependTarget != null && !prependTarget.isEmpty()) {
            return null;
        }

        StringBuilder sb = new StringBuilder();
        sb.append(StartupInstructionsSettings.getInstance().getInstructions());
        String additional = profile.getAdditionalInstructions();
        if (!additional.isBlank()) {
            if (!sb.isEmpty()) sb.append("\n\n");
            sb.append(additional);
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    @Override
    public boolean supportsSessionMessage() {
        return profile.isSupportsSessionMessage();
    }

    @Override
    public boolean sendResourceReferences() {
        return profile.isSendResourceReferences();
    }

    @Nullable
    static AuthMethod parseStandardAuthMethod(@Nullable JsonArray authMethods) {
        if (authMethods == null || authMethods.isEmpty()) return null;
        JsonObject first = authMethods.get(0).getAsJsonObject();
        AuthMethod method = new AuthMethod();
        method.setId(first.has("id") ? first.get("id").getAsString() : "");
        method.setName(first.has("name") ? first.get("name").getAsString() : "");
        method.setDescription(first.has("description") ? first.get("description").getAsString() : "");
        parseTerminalAuthFromMeta(first, method);
        return method;
    }

    static void parseTerminalAuthFromMeta(JsonObject first, AuthMethod method) {
        if (!first.has("_meta")) return;
        JsonObject meta = first.getAsJsonObject("_meta");
        if (!meta.has("terminal-auth")) return;
        JsonObject termAuth = meta.getAsJsonObject("terminal-auth");
        method.setCommand(termAuth.has("command") ? termAuth.get("command").getAsString() : null);
        if (!termAuth.has("args")) return;
        List<String> args = new ArrayList<>();
        for (JsonElement a : termAuth.getAsJsonArray("args")) {
            args.add(a.getAsString());
        }
        method.setArgs(args);
    }

    @Override
    public boolean requiresMcpInSessionNew() {
        return profile.getMcpMethod() == McpInjectionMethod.SESSION_NEW;
    }

    @Override
    public @NotNull String getMcpServerName() {
        return profile.getMcpServerName();
    }

    /**
     * Returns paths that must be bind-mounted read-only into the bwrap sandbox so the agent
     * can access its own auth tokens. The user's home directory is otherwise blocked.
     *
     * <p>Known config directories per agent:
     * <ul>
     *   <li>Copilot CLI — {@code ~/.copilot}, {@code ~/.config/github-copilot}</li>
     *   <li>Claude Code — {@code ~/.claude}</li>
     *   <li>Codex CLI — {@code ~/.codex}</li>
     *   <li>Kiro CLI — {@code ~/.kiro}</li>
     *   <li>Hermes — {@code ~/.hermes}</li>
     * </ul>
     * OpenCode and Junie manage auth via environment variables / the IDE, so they need no
     * additional bind-mounts. Custom/unknown profiles return an empty list; the agent may
     * need to re-authenticate when running sandboxed.
     * </p>
     */
    @Override
    @NotNull
    public List<Path> getSandboxConfigBinds() {
        Path homeDir = Path.of(SystemProperties.getUserHome());
        return AgentConfig.sandboxConfigBindsForAgentId(profile.getId(), homeDir);
    }

}
