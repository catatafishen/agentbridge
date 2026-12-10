package com.github.catatafishen.agentbridge.client.acp;

import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Set;

/**
 * Copies user-defined Copilot agent {@code .md} files from the project to Copilot's global
 * agents directory.
 *
 * <p>Directories copied from (relative to project root):
 * <ol>
 *   <li>{@code .copilot/agents/} — primary; Copilot CLI convention</li>
 *   <li>{@code .github/agents/} — secondary; GitHub ecosystem convention</li>
 *   <li>{@code agents/}         — fallback; generic project agents directory</li>
 * </ol>
 * IO errors are logged as warnings and never propagate to callers.
 */
final class ProjectAgentScanner {

    private static final Logger LOG = Logger.getInstance(ProjectAgentScanner.class);

    private static final String[] AGENT_DIRS = {".copilot/agents", ".github/agents", "agents"};

    private ProjectAgentScanner() {
    }

    /**
     * Copies all discovered project agent {@code .md} files into the global Copilot agents
     * directory ({@code ~/.copilot/agents/}) so the CLI can resolve them via {@code --agent <slug>}.
     * Built-in agent filenames are never overwritten.
     *
     * @param projectBasePath root of the open project
     * @param globalAgentsDir the global agents directory (e.g. {@code ~/.copilot/agents/})
     * @param builtInSlugs    slugs of the hardcoded built-in agents to skip
     */
    static void copyToGlobalAgentsDir(@NotNull Path projectBasePath,
                                      @NotNull Path globalAgentsDir,
                                      @NotNull Set<String> builtInSlugs) {
        for (String relDir : AGENT_DIRS) {
            Path dir = projectBasePath.resolve(relDir);
            if (!Files.isDirectory(dir)) continue;

            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.md")) {
                for (Path file : stream) {
                    copyAgentFile(file, globalAgentsDir, builtInSlugs);
                }
            } catch (IOException e) {
                LOG.warn("ProjectAgentScanner: failed to scan agent directory for copy: " + dir, e);
            }
        }
    }

    private static void copyAgentFile(@NotNull Path file, @NotNull Path globalAgentsDir,
                                      @NotNull Set<String> builtInSlugs) {
        String filename = file.getFileName().toString();
        String slug = filename.substring(0, filename.length() - ".md".length());
        if (builtInSlugs.contains(slug)) {
            LOG.warn("ProjectAgentScanner: skipping '" + filename
                + "' — would shadow built-in agent '" + slug + "'");
            return;
        }
        Path dest = globalAgentsDir.resolve(filename);
        try {
            Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING);
            LOG.info("ProjectAgentScanner: copied " + file + " → " + dest);
        } catch (IOException e) {
            LOG.warn("ProjectAgentScanner: failed to copy " + file + " → " + dest, e);
        }
    }
}
