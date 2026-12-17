package com.github.catatafishen.agentbridge.settings

import com.intellij.ide.util.PropertiesComponent

/**
 * Prompt that is pre-filled and sent automatically once an agent's usage limit resets.
 * An empty value disables the automatic recovery.
 */
object RateLimitRecoverySettings {
    private const val KEY = "agentbridge.rateLimitRecoveryPrompt"

    const val DEFAULT_PROMPT: String =
        "You were interrupted because the usage limit was reached. The limit has now reset. " +
            "Please continue with the task at hand."

    var prompt: String
        get() = PropertiesComponent.getInstance().getValue(KEY, DEFAULT_PROMPT)
        set(value) = PropertiesComponent.getInstance().setValue(KEY, value.trim(), DEFAULT_PROMPT)
}
