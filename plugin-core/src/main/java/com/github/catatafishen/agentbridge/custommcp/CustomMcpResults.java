package com.github.catatafishen.agentbridge.custommcp;

import com.github.catatafishen.agentbridge.psi.ToolImage;
import com.github.catatafishen.agentbridge.psi.ToolResult;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns a {@code tools/call} response from an external MCP server into a {@link ToolResult}, keeping its
 * {@code image} items so they reach the agent instead of being dropped with the rest of the non-text content.
 */
final class CustomMcpResults {

    private static final String KEY_RESULT = "result";
    private static final String KEY_CONTENT = "content";

    private CustomMcpResults() {
    }

    static @NotNull ToolResult fromResponse(@NotNull JsonObject response) {
        if (response.has("error")) {
            return ToolResult.error("Error from MCP server: " + CustomMcpClient.errorMessage(response));
        }
        if (!response.has(KEY_RESULT) || !response.get(KEY_RESULT).isJsonObject()) {
            return ToolResult.success("");
        }
        JsonObject result = response.getAsJsonObject(KEY_RESULT);
        boolean isError = result.has("isError") && result.get("isError").getAsBoolean();
        String text = CustomMcpClient.extractTextContent(result);
        ToolResult base = isError ? ToolResult.error("Error: " + text) : ToolResult.success(text);
        return base.withImages(extractImages(result));
    }

    /**
     * The {@code image} items of an MCP {@code content} array ({@code {"type":"image","data":...,"mimeType":...}}).
     * Items without data or with a non-image MIME type are skipped.
     */
    static @NotNull List<ToolImage> extractImages(@NotNull JsonObject result) {
        List<ToolImage> images = new ArrayList<>();
        if (!result.has(KEY_CONTENT) || !result.get(KEY_CONTENT).isJsonArray()) return images;
        for (JsonElement element : result.getAsJsonArray(KEY_CONTENT)) {
            ToolImage image = element.isJsonObject() ? imageOf(element.getAsJsonObject()) : null;
            if (image != null) images.add(image);
        }
        return images;
    }

    /**
     * The image an MCP content item carries, or null when it is not an image or has no usable data.
     */
    private static @Nullable ToolImage imageOf(@NotNull JsonObject item) {
        if (!"image".equals(stringOf(item, "type"))) return null;
        String data = stringOf(item, "data");
        String mimeType = stringOf(item, "mimeType");
        if (data.isBlank() || !mimeType.startsWith("image/")) return null;
        return new ToolImage(data, mimeType);
    }

    private static @NotNull String stringOf(@NotNull JsonObject obj, @NotNull String key) {
        JsonElement value = obj.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }
}
