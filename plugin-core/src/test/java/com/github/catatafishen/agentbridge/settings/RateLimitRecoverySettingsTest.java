package com.github.catatafishen.agentbridge.settings;

import com.intellij.ide.util.PropertiesComponent;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

/**
 * The recovery prompt is stored in {@link PropertiesComponent}, which treats a value equal to the default as unset.
 * Clearing the field must still turn the feature off rather than bring the default back.
 */
public class RateLimitRecoverySettingsTest extends BasePlatformTestCase {

    private static final String KEY = "agentbridge.rateLimitRecoveryPrompt";

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        PropertiesComponent.getInstance().unsetValue(KEY);
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            PropertiesComponent.getInstance().unsetValue(KEY);
        } finally {
            super.tearDown();
        }
    }

    public void testAnUnsetPromptIsTheDefault() {
        assertEquals(RateLimitRecoverySettings.DEFAULT_PROMPT, RateLimitRecoverySettings.INSTANCE.getPrompt());
    }

    public void testACustomPromptIsStoredTrimmed() {
        RateLimitRecoverySettings.INSTANCE.setPrompt("  keep going  ");

        assertEquals("keep going", RateLimitRecoverySettings.INSTANCE.getPrompt());
    }

    public void testAnEmptyPromptStaysEmptySoTheFeatureIsOff() {
        RateLimitRecoverySettings.INSTANCE.setPrompt("");

        assertEquals("", RateLimitRecoverySettings.INSTANCE.getPrompt());
    }

    public void testABlankPromptIsStoredAsEmpty() {
        RateLimitRecoverySettings.INSTANCE.setPrompt("   ");

        assertEquals("", RateLimitRecoverySettings.INSTANCE.getPrompt());
    }

    public void testSettingTheDefaultAgainKeepsTheDefault() {
        RateLimitRecoverySettings.INSTANCE.setPrompt("custom");
        RateLimitRecoverySettings.INSTANCE.setPrompt(RateLimitRecoverySettings.DEFAULT_PROMPT);

        assertEquals(RateLimitRecoverySettings.DEFAULT_PROMPT, RateLimitRecoverySettings.INSTANCE.getPrompt());
    }
}
