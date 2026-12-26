package com.github.catatafishen.agentbridge.client;

import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;

/**
 * Slash commands the plugin handles itself instead of sending them to the agent. Both the IDE's
 * prompt editor and the web UI offer them, so they are listed once here.
 */
public final class BuiltInSlashCommands {

    public static final String SESSION_RESTART = "/session-restart";
    public static final String SESSION_CLEAR = "/session-clear";

    public static final List<SlashCommandInfo> ALL = List.of(
        new SlashCommandInfo(SESSION_RESTART, "Restart the current session (keep history)"),
        new SlashCommandInfo(SESSION_CLEAR, "Clear the current session and start fresh"));

    private BuiltInSlashCommands() {
    }

    /**
     * The built-in commands followed by the ones the agent offers, the order the completion lists
     * them in.
     */
    public static @NotNull List<SlashCommandInfo> withAgentCommands(@NotNull List<SlashCommandInfo> agentCommands) {
        List<SlashCommandInfo> commands = new ArrayList<>(ALL);
        commands.addAll(agentCommands);
        return List.copyOf(commands);
    }
}
