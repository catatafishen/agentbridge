package com.github.catatafishen.agentbridge.launch;

import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * A user-defined launch environment as stored in settings: an executable and arguments with
 * placeholders (see {@link WrapperCommandBuilder}) that start the agent somewhere else, such as a VM,
 * a container or an ssh host. Placeholders are kept unexpanded so the stored form stays portable.
 */
public final class WrapperDefinition {

    public String id = ""; // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.
    public String name = ""; // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.
    public String executable = ""; // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.
    public List<String> args = new ArrayList<>(); // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.
    /** Address of this machine as seen from inside the environment. */
    public String mcpHost = LaunchEnvironment.LOOPBACK_HOST; // NOSONAR - IntelliJ XmlSerializer persists public state fields directly.

    /** A new definition with a fresh id. */
    @NotNull
    public static WrapperDefinition create(@NotNull String name, @NotNull String executable,
                                           @NotNull List<String> args, @NotNull String mcpHost) {
        WrapperDefinition definition = new WrapperDefinition();
        definition.id = "wrapper-" + UUID.randomUUID();
        definition.name = name;
        definition.executable = executable;
        definition.args = new ArrayList<>(args);
        definition.mcpHost = mcpHost;
        return definition;
    }

    @NotNull
    public WrapperDefinition copy() {
        WrapperDefinition copy = new WrapperDefinition();
        copy.id = id;
        copy.name = name;
        copy.executable = executable;
        copy.args = new ArrayList<>(args);
        copy.mcpHost = mcpHost;
        return copy;
    }

    /** The MCP host, or loopback if none is stored. */
    @NotNull
    public String effectiveMcpHost() {
        return mcpHost == null || mcpHost.isBlank() ? LaunchEnvironment.LOOPBACK_HOST : mcpHost.trim();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof WrapperDefinition that)) return false;
        return id.equals(that.id) && name.equals(that.name) && executable.equals(that.executable)
            && args.equals(that.args) && effectiveMcpHost().equals(that.effectiveMcpHost());
    }

    @Override
    public int hashCode() {
        return id.hashCode();
    }
}
