package com.github.catatafishen.agentbridge.psi.tools.file;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.Map;

/**
 * Decides which files {@code read_file} returns as images rather than text, and how.
 */
final class ImageFiles {

    /**
     * Larger images are refused: they would flood the model's context.
     */
    static final long MAX_BYTES = 5L * 1024 * 1024;

    private static final Map<String, String> MIME_BY_EXTENSION = Map.of(
        "png", "image/png",
        "jpg", "image/jpeg",
        "jpeg", "image/jpeg",
        "gif", "image/gif",
        "webp", "image/webp"
    );

    static final String SUPPORTED_EXTENSIONS = "png, jpg, jpeg, gif, webp";

    private ImageFiles() {
    }

    /**
     * The image MIME type for a path, by extension, or null if it is not a supported image.
     */
    static @Nullable String mimeTypeOf(@NotNull String path) {
        int dot = path.lastIndexOf('.');
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        if (dot < 0 || dot < slash) return null;
        return MIME_BY_EXTENSION.get(path.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /**
     * An error message if the image is too large to send, otherwise null.
     */
    static @Nullable String checkSize(long sizeBytes) {
        if (sizeBytes <= MAX_BYTES) return null;
        return "Error: image is " + formatSize(sizeBytes) + "; images larger than " + formatSize(MAX_BYTES)
            + " are not returned. Resize or crop it first.";
    }

    /**
     * The text that accompanies an image result.
     */
    static @NotNull String describe(@NotNull String path, @NotNull String mimeType, long sizeBytes) {
        return "[image: " + path + ", " + mimeType + ", " + formatSize(sizeBytes) + "]";
    }

    static @NotNull String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
    }
}
