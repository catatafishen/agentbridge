package com.github.catatafishen.agentbridge.settings;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("StartupInstructions")
class StartupInstructionsTest {

    private static final String NUDGE_LABEL = "`[User nudge]: ...`";
    private static final String NOTICE_LABEL = "`[System notice] ...`";

    @Test
    @DisplayName("a template is kept as written and followed by the annotation section")
    void templateIsFollowedByAnnotations() {
        String instructions = StartupInstructions.withAnnotations("My rules.");

        assertTrue(instructions.startsWith("My rules.\n\n"), instructions);
        assertTrue(instructions.contains(NUDGE_LABEL), instructions);
        assertTrue(instructions.contains(NOTICE_LABEL), instructions);
    }

    @Test
    @DisplayName("an empty template still gets the annotation section")
    void emptyTemplateStillGetsAnnotations() {
        assertTrue(StartupInstructions.withAnnotations("").contains(NUDGE_LABEL));
    }

    @Test
    @DisplayName("the editable template does not hold the annotation section, so editing cannot remove it")
    void templateDoesNotHoldAnnotations() {
        String template = StartupInstructions.defaultTemplate();

        assertTrue(template.contains("BEST PRACTICES"), template);
        assertFalse(template.contains("[User nudge]"), template);
        assertFalse(template.contains("[System notice]"), template);
    }

    @Test
    @DisplayName("the bundled instructions explain each label exactly once")
    void bundledExplainsEachLabelOnce() {
        String bundled = StartupInstructions.bundled();

        assertEquals(1, occurrences(bundled, NUDGE_LABEL));
        assertEquals(1, occurrences(bundled, NOTICE_LABEL));
    }

    private static int occurrences(String text, String needle) {
        return text.split(java.util.regex.Pattern.quote(needle), -1).length - 1;
    }
}
