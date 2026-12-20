package com.github.catatafishen.agentbridge.bridge;

import com.github.catatafishen.agentbridge.client.ClientException;
import com.github.catatafishen.agentbridge.services.AgentProfile;
import com.github.catatafishen.agentbridge.settings.BinaryDetector;
import com.github.catatafishen.agentbridge.settings.ProfileBinaryDetector;
import com.github.catatafishen.agentbridge.settings.StartupInstructionsSettings;
import com.intellij.util.SystemProperties;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

/**
 * {@link AgentConfig} driven by an {@link AgentProfile}.
 */
public class ProfileBasedAgentConfig implements AgentConfig {

    private final AgentProfile profile;

    public ProfileBasedAgentConfig(@NotNull AgentProfile profile) {
        this.profile = profile;
    }

    /**
     * Resolves the agent's CLI: the profile's custom binary path if set, else its binary name or
     * alternates on the PATH.
     */
    public @NotNull String findAgentBinary() throws ClientException {
        // 1. User-provided custom path takes priority; validate it exists
        String customPath = profile.getCustomBinaryPath();
        if (!customPath.isEmpty()) {
            File custom = new File(customPath);
            if (custom.exists()) {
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
                return found;
            }
        } else {
            // No primary name - try alternates only
            for (String altName : profile.getAlternateNames()) {
                String found = BinaryDetector.findBinaryPath(altName);
                if (found != null) {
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
