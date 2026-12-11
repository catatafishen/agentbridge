package com.github.catatafishen.agentbridge.custommcp;

import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.UUID;

/**
 * Ready-made server configurations offered by the "New MCP Server" dialog.
 */
public final class CustomMcpPresets {

    private CustomMcpPresets() {
    }

    /**
     * A named starting point for a new server.
     *
     * @param label  name shown in the preset picker
     * @param hint   one-line follow-up advice shown after the preset is applied
     * @param config the prefilled server; {@link #newConfig()} returns a fresh copy with a new id
     */
    public record Preset(@NotNull String label, @NotNull String hint, @NotNull CustomMcpServerConfig config) {

        /**
         * Returns an independent copy of the preset's configuration with its own id.
         */
        @NotNull
        public CustomMcpServerConfig newConfig() {
            CustomMcpServerConfig copy = config.copy();
            copy.setId(UUID.randomUUID().toString());
            return copy;
        }
    }

    public static final Preset PLAYWRIGHT = new Preset(
        "Playwright",
        "Screenshots and traces go to .playwright-mcp in the project root; consider adding it to .gitignore.",
        playwright()
    );

    private static final List<Preset> ALL = List.of(PLAYWRIGHT);

    @NotNull
    public static List<Preset> all() {
        return ALL;
    }

    @NotNull
    private static CustomMcpServerConfig playwright() {
        CustomMcpServerConfig config = new CustomMcpServerConfig();
        config.setName("Playwright");
        config.setType(CustomMcpServerConfig.TYPE_STDIO);
        config.setCommandParts(List.of(
            "npx", "@playwright/mcp@latest", "--output-dir", CustomMcpLaunchSpec.PROJECT_DIR + "/.playwright-mcp"));
        config.setProjectRootWorkingDirectory(true);
        return config;
    }
}
