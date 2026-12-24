package com.github.catatafishen.agentbridge.session;

import com.github.catatafishen.agentbridge.settings.AgentBridgeStorageSettings;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/**
 * Where files the user attaches to a prompt are kept: pasted into the IDE's prompt editor or
 * uploaded from the web UI. They go to the project's AgentBridge storage, not the project, so
 * attaching a screenshot does not add it to the user's sources.
 */
public final class PastedFiles {

    private static final String PASTES_SUBDIR = "pastes";
    private static final String FALLBACK_NAME = "pasted";
    private static final Set<String> IMAGE_EXTENSIONS = Set.of(
        ".png", ".jpg", ".jpeg", ".gif", ".bmp", ".webp", ".tiff", ".tif");

    private PastedFiles() {
    }

    /**
     * The project's paste directory, created when missing.
     */
    public static @NotNull Path directory(@NotNull Project project) throws IOException {
        Path pastes = AgentBridgeStorageSettings.getInstance().getProjectStorageDir(project).resolve(PASTES_SUBDIR);
        Files.createDirectories(pastes);
        return pastes;
    }

    /**
     * A path in {@code dir} for {@code requestedName} that no file has yet. The name is reduced to
     * letters, digits, {@code .}, {@code -} and {@code _}, so it cannot leave {@code dir}; on a
     * collision {@code -1}, {@code -2}, ... goes before the extension.
     */
    public static @NotNull Path uniqueTarget(@NotNull Path dir, @NotNull String requestedName) {
        String safe = sanitize(requestedName);
        Path first = dir.resolve(safe);
        if (!Files.exists(first)) return first;
        int dot = safe.lastIndexOf('.');
        String stem = dot > 0 ? safe.substring(0, dot) : safe;
        String extension = dot > 0 ? safe.substring(dot) : "";
        for (int i = 1; ; i++) {
            Path candidate = dir.resolve(stem + "-" + i + extension);
            if (!Files.exists(candidate)) return candidate;
        }
    }

    /**
     * Whether the agent gets this file as an image rather than as a file reference.
     */
    public static boolean isImage(@NotNull String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        return IMAGE_EXTENSIONS.stream().anyMatch(lower::endsWith);
    }

    private static String sanitize(String name) {
        StringBuilder cleaned = new StringBuilder(name.length());
        name.codePoints().forEach(c -> cleaned.appendCodePoint(
            Character.isLetterOrDigit(c) || c == '.' || c == '-' || c == '_' ? c : '_'));
        String result = cleaned.toString();
        // Only dots would name the directory itself or its parent.
        return result.isEmpty() || result.chars().allMatch(c -> c == '.') ? FALLBACK_NAME : result;
    }
}
