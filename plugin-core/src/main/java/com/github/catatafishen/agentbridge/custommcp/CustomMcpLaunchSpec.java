package com.github.catatafishen.agentbridge.custommcp;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * How a stdio MCP server is actually launched: the stored configuration with {@code $PROJECT_DIR$}
 * placeholders expanded, plus the working directory. The stored {@link CustomMcpServerConfig} keeps
 * the placeholders so that {@code customMcp.xml} stays portable between machines.
 *
 * @param workingDirectory the directory to start the process in, or {@code null} to inherit the IDE's
 */
public record CustomMcpLaunchSpec(
    @NotNull String command,
    @NotNull List<String> args,
    @NotNull Map<String, String> environment,
    @Nullable Path workingDirectory
) {

    /**
     * Placeholder replaced by the project's base directory in the command, args and environment values.
     * Same token as in IntelliJ's own {@code .idea} files.
     */
    public static final String PROJECT_DIR = "$PROJECT_DIR$";

    /**
     * Expands placeholders and resolves the working directory for {@code server}.
     *
     * @param projectDir the project's base directory, or {@code null} for a project without one
     * @throws IOException if a placeholder or the project-root working directory is requested
     *                     but the project has no base directory
     */
    @NotNull
    public static CustomMcpLaunchSpec resolve(
        @NotNull CustomMcpServerConfig server,
        @Nullable String projectDir
    ) throws IOException {
        List<String> args = new ArrayList<>();
        for (String arg : server.getEffectiveArgs()) {
            args.add(expand(arg, projectDir));
        }
        Map<String, String> environment = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : server.getEnvironmentMap().entrySet()) {
            environment.put(entry.getKey(), expand(entry.getValue(), projectDir));
        }
        Path workingDirectory = null;
        if (server.isProjectRootWorkingDirectory()) {
            if (projectDir == null) {
                throw new IOException("Error: '" + server.getName() + "' is set to run in the project root, "
                    + "but this project has no base directory. Untick 'Run in project root' for this server.");
            }
            workingDirectory = Path.of(projectDir);
        }
        return new CustomMcpLaunchSpec(
            expand(server.getEffectiveCommand(), projectDir), args, environment, workingDirectory);
    }

    /**
     * Replaces every {@value #PROJECT_DIR} in {@code value} with the project's base directory, using the
     * platform's path separators. Other {@code $...$} text is left untouched.
     *
     * @throws IOException if {@code value} contains the placeholder but {@code projectDir} is null
     */
    @NotNull
    static String expand(@NotNull String value, @Nullable String projectDir) throws IOException {
        if (!value.contains(PROJECT_DIR)) return value;
        if (projectDir == null) {
            throw new IOException("Error: '" + value + "' uses " + PROJECT_DIR
                + ", but this project has no base directory. Use an absolute path instead.");
        }
        return value.replace(PROJECT_DIR, Path.of(projectDir).toString());
    }

    /**
     * One-line human-readable form of {@code server}'s launch command for the settings dialog. Never
     * throws: a problem resolving the command is returned as the text to show.
     */
    @NotNull
    public static String describe(@NotNull CustomMcpServerConfig server, @Nullable String projectDir) {
        try {
            CustomMcpLaunchSpec spec = resolve(server, projectDir);
            List<String> parts = new ArrayList<>();
            parts.add(spec.command());
            parts.addAll(spec.args());
            String line = String.join(" ", parts);
            return spec.workingDirectory() == null ? line : line + "  (in " + spec.workingDirectory() + ")";
        } catch (IOException e) {
            return e.getMessage();
        }
    }
}
