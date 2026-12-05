package com.github.catatafishen.agentbridge.ui

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PromptHistoryIndicatorTextTest {

    @Test
    fun `text contains position and size`() {
        assertTrue(PromptHistoryIndicatorText.format(2, 5).contains("2/5"))
    }
}
