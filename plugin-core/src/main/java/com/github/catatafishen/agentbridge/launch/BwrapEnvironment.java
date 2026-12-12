package com.github.catatafishen.agentbridge.launch;

import com.github.catatafishen.agentbridge.sandbox.BwrapSandbox;
import com.intellij.openapi.util.SystemInfo;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.List;

/**
 * Runs the agent inside a bubblewrap sandbox on this machine (Linux only). The home directory and
 * the project contents are hidden from the agent's built-in tools; it reaches the project through
 * the AgentBridge MCP tools. The network namespace is shared, so the agent reaches MCP on loopback.
 */
public final class BwrapEnvironment extends LocalEnvironment {

    public static final String BWRAP_ID = "bwrap";
    public static final BwrapEnvironment INSTANCE = new BwrapEnvironment();

    private BwrapEnvironment() {
    }

    @Override
    public @NotNull String id() {
        return BWRAP_ID;
    }

    @Override
    public @NotNull String displayName() {
        return "Bubblewrap sandbox";
    }

    /**
     * No: the stdio bridge runs the IDE's Java runtime and the plugin jar by host path, and the
     * sandbox hides the home directory (where both usually live) and the project (where Claude's
     * config file would be written). Agents in the sandbox connect over HTTP instead.
     */
    @Override
    public boolean supportsStdioMcp() {
        return false;
    }

    @Override
    public @Nullable String unavailableReason() {
        if (!SystemInfo.isLinux) return "Bubblewrap is only available on Linux";
        if (!BwrapSandbox.isAvailable()) {
            // The result is cached; check again so installing bubblewrap takes effect without a restart.
            BwrapSandbox.forceRecheck();
            if (!BwrapSandbox.isAvailable()) return "bwrap is not installed (install the bubblewrap package)";
        }
        return null;
    }

    @Override
    public @NotNull List<String> wrap(@NotNull LaunchRequest request) throws IOException {
        String reason = unavailableReason();
        if (reason != null) {
            throw new IOException("Cannot start the agent in the Bubblewrap sandbox: " + reason + ".");
        }
        return BwrapSandbox.wrapCommand(
            request.agentCommand(), request.agentBinary(), request.configDirs(), request.projectDir());
    }

    /**
     * The sandbox command for the settings preview. Unlike {@link #wrap} this works on any OS and
     * without bwrap installed, so the preview can always show what would run.
     */
    @NotNull
    public List<String> preview(@NotNull LaunchRequest request) {
        return BwrapSandbox.previewCommand(
            request.agentBinary(), request.configDirs(), request.projectDir(), request.agentCommand());
    }
}
