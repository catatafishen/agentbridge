package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.ui.side.TodoDatabaseReader;
import com.github.catatafishen.agentbridge.ui.side.TodoDatabaseReader.TodoItem;
import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * What the active agent keeps in its session directory, as the IDE's Plan tab shows it: the plan
 * ({@code plan.md}), the task database ({@code session.db}) and the list of files.
 *
 * @param available      whether a session directory exists; false while no agent runs
 * @param plan           the plan's Markdown, or {@code null} when there is none
 * @param planTruncated  only the start of a very long plan is included
 * @param todos          the tasks of {@code session.db}, in progress first
 * @param files          the files of the directory, by relative path; names only, never contents
 * @param filesTruncated the directory holds more files than are listed
 */
public record WebSessionContent(boolean available, @Nullable String plan, boolean planTruncated,
                                @NotNull List<TodoItem> todos, @NotNull List<SessionFile> files,
                                boolean filesTruncated) {

    private static final Logger LOG = Logger.getInstance(WebSessionContent.class);

    static final String PLAN_FILE = "plan.md";
    static final String TODO_DATABASE = "session.db";
    static final int MAX_PLAN_CHARS = 100_000;
    static final int MAX_FILES = 200;
    /**
     * Session directories are shallow; this bounds the walk if one is not.
     */
    private static final int MAX_DEPTH = 4;

    public static final WebSessionContent NONE = new WebSessionContent(false, null, false, List.of(), List.of(), false);

    /**
     * @param path     relative to the session directory, with {@code /} separators
     * @param modified epoch milliseconds
     */
    public record SessionFile(@NotNull String path, long size, long modified) {
    }

    /**
     * Reads a session directory; {@link #NONE} when there is none. Does file I/O: not on the EDT.
     */
    public static @NotNull WebSessionContent read(@Nullable Path directory) {
        if (directory == null || !Files.isDirectory(directory)) return NONE;
        String plan = null;
        boolean planTruncated = false;
        Path planFile = directory.resolve(PLAN_FILE);
        if (Files.isRegularFile(planFile)) {
            try {
                plan = Files.readString(planFile, StandardCharsets.UTF_8);
                if (plan.length() > MAX_PLAN_CHARS) {
                    plan = plan.substring(0, MAX_PLAN_CHARS);
                    planTruncated = true;
                }
            } catch (IOException e) {
                LOG.warn("Could not read the agent's plan " + planFile, e);
            }
        }
        List<TodoItem> todos = TodoDatabaseReader.readTodos(directory.resolve(TODO_DATABASE).toFile());
        List<SessionFile> files = listFiles(directory);
        boolean filesTruncated = files.size() > MAX_FILES;
        return new WebSessionContent(true, plan, planTruncated, todos,
            filesTruncated ? files.subList(0, MAX_FILES) : files, filesTruncated);
    }

    /**
     * Regular files, sorted by path, leaving out hidden ones; one more than the limit at most.
     */
    private static @NotNull List<SessionFile> listFiles(@NotNull Path directory) {
        List<SessionFile> files = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(directory, MAX_DEPTH)) {
            paths.filter(Files::isRegularFile)
                .filter(path -> !isHidden(directory.relativize(path)))
                .sorted(Comparator.comparing(path -> directory.relativize(path).toString()))
                .limit(MAX_FILES + 1L)
                .forEach(path -> files.add(describe(directory, path)));
        } catch (IOException | java.io.UncheckedIOException e) {
            LOG.warn("Could not list the agent's session directory " + directory, e);
        }
        return files;
    }

    private static boolean isHidden(@NotNull Path relative) {
        for (Path part : relative) {
            if (part.toString().startsWith(".")) return true;
        }
        return false;
    }

    private static @NotNull SessionFile describe(@NotNull Path directory, @NotNull Path file) {
        String relative = directory.relativize(file).toString().replace(file.getFileSystem().getSeparator(), "/");
        try {
            return new SessionFile(relative, Files.size(file), Files.getLastModifiedTime(file).toMillis());
        } catch (IOException e) {
            // Removed between listing and reading; shown without size rather than dropped.
            return new SessionFile(relative, -1, -1);
        }
    }
}
