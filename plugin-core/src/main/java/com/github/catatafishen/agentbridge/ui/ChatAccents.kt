package com.github.catatafishen.agentbridge.ui

/**
 * Which accent the chat's message bubbles get, from the colour keys the user saved. Shared by the
 * IDE's chat panel and the web UI so both colour the same conversation the same way.
 */
object ChatAccents {

    /**
     * The main agent's accent, and its slot in [ChatTheme.SA_PAIRS] or -1 when it came from elsewhere.
     * Sub-agent colours skip that slot.
     */
    data class AgentAccent(val pair: ColorPair, val slot: Int)

    /**
     * Precedence: the agent's own colour ([clientKey]) → the project-wide agent colour ([projectKey]) →
     * the palette slot of [profileId] → [ChatTheme.AGENT_PAIR].
     */
    @JvmStatic
    fun agent(clientKey: String?, projectKey: String?, profileId: String): AgentAccent {
        ThemeColor.fromKey(clientKey)?.let { return AgentAccent(it.pair, -1) }
        ThemeColor.fromKey(projectKey)?.let { return AgentAccent(it.pair, -1) }
        if (profileId.isNotEmpty()) {
            val slot = ChatTheme.agentColorIndex(profileId)
            return AgentAccent(ChatTheme.SA_PAIRS[slot], slot)
        }
        return AgentAccent(ChatTheme.AGENT_PAIR, -1)
    }

    /** The user's accent: the colour the user picked, or [ChatTheme.USER_PAIR]. */
    @JvmStatic
    fun user(key: String?): ColorPair = ThemeColor.fromKey(key)?.pair ?: ChatTheme.USER_PAIR
}
