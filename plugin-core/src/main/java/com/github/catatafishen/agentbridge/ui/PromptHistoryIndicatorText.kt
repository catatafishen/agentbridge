package com.github.catatafishen.agentbridge.ui

/** Builds the text of the banner shown while browsing the prompt history. */
internal object PromptHistoryIndicatorText {
    fun format(position: Int, size: Int): String =
        "Prompt history $position/$size  ·  ↑ older  ↓ newer  ·  type or move the cursor to leave"
}
