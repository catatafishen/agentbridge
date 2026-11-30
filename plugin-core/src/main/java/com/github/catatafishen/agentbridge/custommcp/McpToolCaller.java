package com.github.catatafishen.agentbridge.custommcp;

import com.github.catatafishen.agentbridge.psi.ToolResult;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;

/**
 * Abstraction over the MCP client's tool invocation. Enables testing
 * {@link CustomMcpToolProxy} without requiring a real HTTP connection.
 */
@FunctionalInterface
public interface McpToolCaller {
    /**
     * Calls the tool; the result keeps the server's text, error flag and images. Failures are returned, not thrown.
     */
    @NotNull ToolResult callTool(@NotNull String toolName, @NotNull JsonObject args);
}
