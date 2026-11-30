package com.github.catatafishen.agentbridge.psi;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Structured result from a tool execution, carrying the text content, an explicit
 * {@link #isError()} flag, and any images the tool returns.
 *
 * <p>Replaces the previous convention of inferring errors from {@code resultText.startsWith("Error")},
 * which was fragile and broke whenever text was prepended to the content (e.g., usage warnings
 * from {@link com.github.catatafishen.agentbridge.psi.tools.Tool}).</p>
 *
 * <p><b>Creating instances:</b></p>
 * <ul>
 *   <li>{@link #success(String)} — tool completed normally</li>
 *   <li>{@link #error(String)} — tool failed; content is the error message</li>
 *   <li>{@link #of(String)} — legacy boundary: wraps a raw string result by inferring
 *       {@code isError} from {@link ToolError#isError(String)} (use only at the
 *       {@code execute(JsonObject)} → {@code execute(JsonObject, String)} boundary)</li>
 *   <li>{@link #withImages(List)} — attaches images, sent to the agent as MCP {@code image} items</li>
 * </ul>
 */
public record ToolResult(@Nullable String content, boolean isError, @NotNull List<ToolImage> images) {

    public ToolResult {
        images = List.copyOf(images);
    }

    public ToolResult(@Nullable String content, boolean isError) {
        this(content, isError, List.of());
    }

    /**
     * Creates a successful result. Content may be null if the tool has no output.
     */
    public static @NotNull ToolResult success(@Nullable String content) {
        return new ToolResult(content, false);
    }

    /**
     * Creates an error result. The content is the error message shown to the agent.
     */
    public static @NotNull ToolResult error(@NotNull String content) {
        return new ToolResult(content, true);
    }

    /**
     * Wraps a legacy String result, inferring {@code isError} via {@link ToolError#isError(String)}.
     * Use only at the boundary where a single-arg {@code execute(JsonObject)} String is promoted
     * to a {@code ToolResult}. Prefer {@link #success} or {@link #error} for new code.
     */
    public static @NotNull ToolResult of(@Nullable String content) {
        return new ToolResult(content, ToolError.isError(content));
    }

    /**
     * Returns the content, or an empty string if {@code content} is null.
     */
    public @NotNull String contentOrEmpty() {
        return Objects.requireNonNullElse(content, "");
    }

    /**
     * Returns a copy with the given images attached; the text and error flag are unchanged.
     */
    public @NotNull ToolResult withImages(@NotNull List<ToolImage> newImages) {
        return new ToolResult(content, isError, newImages);
    }

    /**
     * Returns a copy with the given text; the error flag and images are unchanged.
     */
    public @NotNull ToolResult withContent(@Nullable String newContent) {
        return new ToolResult(newContent, isError, images);
    }
}
