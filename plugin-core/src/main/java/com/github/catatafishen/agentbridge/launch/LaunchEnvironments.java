package com.github.catatafishen.agentbridge.launch;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Resolves stored launch environment ids to {@link LaunchEnvironment}s. */
public final class LaunchEnvironments {

    private LaunchEnvironments() {
    }

    /** This machine, the Bubblewrap sandbox, then the user's wrappers in display order. */
    @NotNull
    public static List<LaunchEnvironment> all(@NotNull List<WrapperDefinition> wrappers) {
        List<LaunchEnvironment> all = new ArrayList<>();
        all.add(HostEnvironment.INSTANCE);
        all.add(BwrapEnvironment.INSTANCE);
        for (WrapperDefinition wrapper : wrappers) {
            all.add(new WrapperEnvironment(wrapper));
        }
        return all;
    }

    /** The environment with {@code id}, or {@code null} if no such environment exists. */
    @Nullable
    public static LaunchEnvironment byId(@NotNull String id, @NotNull List<WrapperDefinition> wrappers) {
        for (LaunchEnvironment environment : all(wrappers)) {
            if (environment.id().equals(id)) return environment;
        }
        return null;
    }

    /**
     * The environment {@code agentId} is set to run in, checked to be usable for that agent.
     *
     * @param agentDisplayName used in error messages, e.g. "Claude CLI"
     * @throws IOException if the selection no longer exists, the environment is unavailable, or the
     *                     agent cannot run in it. The agent is never silently started elsewhere.
     */
    @NotNull
    public static LaunchEnvironment requireForAgent(@NotNull String agentId, @NotNull String agentDisplayName)
        throws IOException {
        LaunchEnvironmentSettings settings = LaunchEnvironmentSettings.getInstance();
        String id = settings.getSelectedId(agentId);
        LaunchEnvironment environment = byId(id, settings.getWrappers());
        String fix = " Change \"Run in\" in Settings | Tools | AgentBridge | Agents | " + agentDisplayName + ".";
        if (environment == null) {
            throw new IOException(agentDisplayName + " is set to run in launch environment '" + id
                + "', which no longer exists." + fix);
        }
        String unavailable = environment.unavailableReason();
        if (unavailable != null) {
            throw new IOException(agentDisplayName + " is set to run in '" + environment.displayName()
                + "', which cannot be used: " + sentence(unavailable) + fix);
        }
        String blocking = LaunchCompatibility.blockingReason(agentId, environment);
        if (blocking != null) {
            throw new IOException(agentDisplayName + " cannot run in '" + environment.displayName() + "': "
                + sentence(blocking) + fix);
        }
        return environment;
    }

    @NotNull
    private static String sentence(@NotNull String text) {
        return text.endsWith(".") ? text : text + ".";
    }
}
