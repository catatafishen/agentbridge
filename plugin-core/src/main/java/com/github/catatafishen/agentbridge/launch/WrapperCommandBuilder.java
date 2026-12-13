package com.github.catatafishen.agentbridge.launch;

import com.intellij.execution.CommandLineUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Validates a {@link WrapperDefinition} and expands its placeholders into the command that starts
 * the agent. Pure: no settings, no processes, no filesystem access.
 *
 * <p>Exactly one of {@link #AGENT_COMMAND} and {@link #AGENT_SHELL_COMMAND} marks where the agent
 * command goes:</p>
 * <ul>
 *   <li>{@link #AGENT_COMMAND} must be a whole argument and expands to the agent binary and its
 *   arguments as separate arguments. Use it for {@code docker run ...} or a launcher script.</li>
 *   <li>{@link #AGENT_SHELL_COMMAND} expands to one POSIX shell string that exports AgentBridge's
 *   environment variables, changes to the project directory and {@code exec}s the agent. Use it
 *   where the command crosses a shell boundary, such as {@code ssh host ...}.</li>
 * </ul>
 */
public final class WrapperCommandBuilder {

    public static final String AGENT_COMMAND = "{agentCommand}";
    public static final String AGENT_SHELL_COMMAND = "{agentShellCommand}";
    public static final String MCP_PORT = "{mcpPort}";
    public static final String MCP_URL = "{mcpUrl}";
    public static final String AGENT_ID = "{agentId}";
    /** Same token as custom MCP servers and IntelliJ's own {@code .idea} files. */
    public static final String PROJECT_DIR = "$PROJECT_DIR$";

    /** All placeholders, in the order the settings UI lists them. */
    public static final List<String> PLACEHOLDERS =
        List.of(AGENT_COMMAND, AGENT_SHELL_COMMAND, PROJECT_DIR, MCP_PORT, MCP_URL, AGENT_ID);

    private static final Pattern BRACE_TOKEN = Pattern.compile("\\{[A-Za-z]+}");

    /**
     * What the placeholders expand to for one launch.
     *
     * @param agentCommand the agent binary and its arguments
     * @param agentEnv     variables AgentBridge sets for the agent; exported by {@link #AGENT_SHELL_COMMAND}
     * @param projectDir   the project's base directory, or {@code null}
     * @param mcpUrl       the MCP URL as the agent must use it
     */
    public record Context(
        @NotNull List<String> agentCommand,
        @NotNull Map<String, String> agentEnv,
        @Nullable String projectDir,
        @NotNull String agentId,
        int mcpPort,
        @NotNull String mcpUrl
    ) {
    }

    private WrapperCommandBuilder() {
    }

    /** Problems that prevent {@code definition} from being used; empty if it is valid. */
    @NotNull
    public static List<String> validate(@NotNull WrapperDefinition definition) {
        List<String> problems = new ArrayList<>();
        if (definition.name.isBlank()) problems.add("Name is empty.");
        if (definition.executable.isBlank()) problems.add("Executable is empty.");
        problems.addAll(commandSlotProblems(definition.args));
        problems.addAll(unknownPlaceholderProblems(definition));
        return problems;
    }

    /** Problems with where the agent command goes: exactly one slot, and {@link #AGENT_COMMAND} on its own line. */
    @NotNull
    private static List<String> commandSlotProblems(@NotNull List<String> args) {
        List<String> problems = new ArrayList<>();
        long commandSlots = args.stream()
            .filter(arg -> arg.equals(AGENT_COMMAND) || arg.contains(AGENT_SHELL_COMMAND))
            .count();
        if (commandSlots == 0) {
            problems.add("Arguments must contain " + AGENT_COMMAND + " or " + AGENT_SHELL_COMMAND
                + ": that is where the agent's own command goes.");
        } else if (commandSlots > 1) {
            problems.add("Use " + AGENT_COMMAND + " or " + AGENT_SHELL_COMMAND + " exactly once.");
        }
        for (String arg : args) {
            if (arg.contains(AGENT_COMMAND) && !arg.equals(AGENT_COMMAND)) {
                problems.add(AGENT_COMMAND + " must be on its own line because it expands to several "
                    + "arguments. To embed the agent command in a string, use " + AGENT_SHELL_COMMAND + ".");
            }
        }
        return problems;
    }

    /** One problem per distinct {@code {token}} in the executable or arguments that is not a placeholder. */
    @NotNull
    private static List<String> unknownPlaceholderProblems(@NotNull WrapperDefinition definition) {
        List<String> problems = new ArrayList<>();
        Set<String> unknown = new LinkedHashSet<>();
        for (String value : allValues(definition)) {
            Matcher matcher = BRACE_TOKEN.matcher(value);
            while (matcher.find()) {
                if (!PLACEHOLDERS.contains(matcher.group())) unknown.add(matcher.group());
            }
        }
        for (String token : unknown) {
            problems.add("Unknown placeholder " + token + ". Available: " + String.join(", ", PLACEHOLDERS) + ".");
        }
        return problems;
    }

    /** Whether {@code value} contains a placeholder that is only known at launch. */
    public static boolean containsPlaceholder(@NotNull String value) {
        return value.contains(PROJECT_DIR) || BRACE_TOKEN.matcher(value).find();
    }

    /**
     * The command for {@code definition} with every placeholder expanded. The executable is returned
     * as written; resolving it on PATH is up to the caller.
     *
     * @throws IOException if the definition is invalid or uses {@link #PROJECT_DIR} without a project directory
     */
    @NotNull
    public static List<String> build(@NotNull WrapperDefinition definition, @NotNull Context context)
        throws IOException {
        List<String> problems = validate(definition);
        if (!problems.isEmpty()) {
            throw new IOException("Launch environment '" + definition.name + "' is not valid: " + problems.getFirst());
        }
        List<String> command = new ArrayList<>();
        command.add(expand(definition.executable.trim(), context));
        for (String arg : definition.args) {
            if (arg.equals(AGENT_COMMAND)) {
                command.addAll(context.agentCommand());
            } else {
                command.add(expand(arg, context));
            }
        }
        return command;
    }

    /**
     * One POSIX shell command that recreates the agent's launch on the other side of a shell
     * boundary: {@code export K='v'; cd '<project>' && exec '<agent>' '<arg>' ...}. Variables are
     * sorted so the output is stable.
     */
    @NotNull
    public static String shellCommand(@NotNull Context context) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : new TreeMap<>(context.agentEnv()).entrySet()) {
            sb.append("export ").append(entry.getKey()).append('=')
                .append(CommandLineUtil.posixQuote(entry.getValue())).append("; ");
        }
        if (context.projectDir() != null) {
            sb.append("cd ").append(CommandLineUtil.posixQuote(context.projectDir())).append(" && ");
        }
        sb.append("exec");
        for (String part : context.agentCommand()) {
            sb.append(' ').append(CommandLineUtil.posixQuote(part));
        }
        return sb.toString();
    }

    @NotNull
    private static String expand(@NotNull String value, @NotNull Context context) throws IOException {
        String result = value;
        if (result.contains(PROJECT_DIR)) {
            if (context.projectDir() == null) {
                throw new IOException("'" + value + "' uses " + PROJECT_DIR
                    + ", but this project has no base directory.");
            }
            result = result.replace(PROJECT_DIR, Path.of(context.projectDir()).toString());
        }
        return result
            .replace(MCP_PORT, Integer.toString(context.mcpPort()))
            .replace(MCP_URL, context.mcpUrl())
            .replace(AGENT_ID, context.agentId())
            .replace(AGENT_SHELL_COMMAND, shellCommand(context));
    }

    @NotNull
    private static List<String> allValues(@NotNull WrapperDefinition definition) {
        List<String> values = new ArrayList<>(definition.args);
        values.add(definition.executable);
        return values;
    }
}
