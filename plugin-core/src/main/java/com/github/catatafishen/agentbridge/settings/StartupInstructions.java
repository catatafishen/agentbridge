package com.github.catatafishen.agentbridge.settings;

import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/**
 * Assembles the startup instructions from the bundled texts.
 *
 * <p>They have two parts. The template is the user's to replace in settings. The explanation of the
 * annotations the plugin adds to tool results ({@code [User nudge]}, {@code [System notice]}) is not: it
 * describes what the plugin does whatever the template says, and an agent that has not read it cannot tell
 * a nudge from injected text. It is therefore appended to every template, custom ones included.</p>
 */
public final class StartupInstructions {

    private static final String TEMPLATE_RESOURCE = "/default-startup-instructions.md";
    private static final String ANNOTATIONS_RESOURCE = "/tool-output-annotations.md";

    private StartupInstructions() {
    }

    /**
     * The bundled template, without the annotation section. This is the part the user can edit.
     */
    public static @NotNull String defaultTemplate() {
        return readBundled(TEMPLATE_RESOURCE);
    }

    /**
     * The complete instructions for a user who has not customised the template.
     */
    public static @NotNull String bundled() {
        return withAnnotations(defaultTemplate());
    }

    /**
     * Completes {@code template} with the section that explains tool output annotations.
     */
    public static @NotNull String withAnnotations(@NotNull String template) {
        return template + "\n\n" + readBundled(ANNOTATIONS_RESOURCE);
    }

    private static @NotNull String readBundled(@NotNull String resource) {
        try (InputStream is = StartupInstructions.class.getResourceAsStream(resource)) {
            if (is == null) {
                throw new IllegalStateException("Bundled resource " + resource + " is missing from the plugin");
            }
            return InstructionBuilder.build(new String(is.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read bundled resource " + resource, e);
        }
    }
}
