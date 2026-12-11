package com.github.catatafishen.agentbridge.custommcp;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CustomMcpPresetsTest {

    @Test
    @DisplayName("playwright preset writes into the project via the placeholder and runs in the project root")
    void playwrightPresetUsesProjectDir() {
        CustomMcpServerConfig config = CustomMcpPresets.PLAYWRIGHT.newConfig();

        assertTrue(config.isStdio());
        assertTrue(config.isProjectRootWorkingDirectory());
        assertEquals("npx", config.getEffectiveCommand());
        assertEquals(
            List.of("@playwright/mcp@latest", "--output-dir", "$PROJECT_DIR$/.playwright-mcp"),
            config.getEffectiveArgs());
    }

    @Test
    @DisplayName("each use of a preset gets its own id and does not alias the template")
    void newConfigIsIndependent() {
        CustomMcpServerConfig first = CustomMcpPresets.PLAYWRIGHT.newConfig();
        CustomMcpServerConfig second = CustomMcpPresets.PLAYWRIGHT.newConfig();

        assertNotEquals(first.getId(), second.getId());
        first.setName("renamed");
        assertEquals("Playwright", second.getName());
        assertEquals("Playwright", CustomMcpPresets.PLAYWRIGHT.config().getName());
    }

    @Test
    @DisplayName("preset labels are unique and listed")
    void labelsAreUnique() {
        List<String> labels = CustomMcpPresets.all().stream().map(CustomMcpPresets.Preset::label).toList();

        assertTrue(labels.contains("Playwright"));
        assertEquals(labels.size(), labels.stream().distinct().count());
    }
}
