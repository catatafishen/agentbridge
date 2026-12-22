package com.github.catatafishen.agentbridge.custommcp;

import com.github.catatafishen.agentbridge.services.AgentProfileManager;
import org.jetbrains.annotations.Nullable;

import java.util.Set;

/**
 * Which agents are known to pick up a changed tool list in a running session.
 *
 * <p>The MCP server sends {@code notifications/tools/list_changed} when a custom MCP server is
 * switched on or off, but agents are free to ignore it. Only agents confirmed to re-list their
 * tools are trusted; for every other agent the user is told the session may need a restart.</p>
 */
public final class ToolListRefreshPolicy {

    /**
     * Agents confirmed to see tool changes without a restart. The built-in Koog agent lists the
     * tools again at the start of every turn. Add an agent here only after checking that it
     * re-lists tools after the notification over the stdio proxy.
     */
    private static final Set<String> LIVE_TOOL_LIST_PROFILES = Set.of(AgentProfileManager.KOOG_PROFILE_ID);

    private ToolListRefreshPolicy() {
    }

    /**
     * Whether the agent profile is confirmed to see tool changes in a running session.
     */
    public static boolean picksUpToolChangesLive(@Nullable String profileId) {
        return profileId != null && LIVE_TOOL_LIST_PROFILES.contains(profileId);
    }

    /**
     * Whether to tell the user that switching a server on or off may need a session restart:
     * only while an agent is connected (otherwise the next session lists the tools afresh), and
     * only for agents not confirmed to pick the change up live.
     */
    public static boolean needsRestartNotice(@Nullable String profileId, boolean agentConnected) {
        return agentConnected && !picksUpToolChangesLive(profileId);
    }
}
