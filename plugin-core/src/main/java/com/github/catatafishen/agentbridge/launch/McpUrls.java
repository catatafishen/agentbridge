package com.github.catatafishen.agentbridge.launch;

import org.jetbrains.annotations.NotNull;

/** Builds the URL an agent uses to reach this project's in-IDE MCP server. */
public final class McpUrls {

    private McpUrls() {
    }

    /**
     * @param host the host as seen by the agent (see {@link LaunchEnvironment#mcpHost()}); IPv6
     *             literals are bracketed
     * @param port the MCP server port
     * @param path the endpoint path, starting with {@code /}
     */
    @NotNull
    public static String http(@NotNull String host, int port, @NotNull String path) {
        String authority = host.indexOf(':') >= 0 && !host.startsWith("[") ? "[" + host + "]" : host;
        return "http://" + authority + ":" + port + path;
    }
}
