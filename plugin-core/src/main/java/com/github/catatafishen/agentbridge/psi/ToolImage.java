package com.github.catatafishen.agentbridge.psi;

import org.jetbrains.annotations.NotNull;

import java.util.Base64;
import java.util.Objects;

/**
 * An image a tool returns alongside its text, sent to the agent as an MCP {@code image} content item
 * so a vision-capable model can look at it.
 *
 * @param base64Data the image bytes, base64-encoded (no {@code data:} prefix)
 * @param mimeType   the image type, e.g. {@code image/png}
 */
public record ToolImage(@NotNull String base64Data, @NotNull String mimeType) {

    public ToolImage {
        Objects.requireNonNull(base64Data, "base64Data");
        Objects.requireNonNull(mimeType, "mimeType");
    }

    public static @NotNull ToolImage of(byte @NotNull [] bytes, @NotNull String mimeType) {
        return new ToolImage(Base64.getEncoder().encodeToString(bytes), mimeType);
    }
}
