package com.github.catatafishen.agentbridge.psi;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Which of the agent's file operations Follow Agent opens in the editor (and leaves open).
 * An operation outside the scope is treated as if Follow Agent were off: a file opened only
 * to collect analysis data is closed again afterwards.
 */
public enum FollowAgentScope {

    READS_AND_EDITS(true, true),
    EDITS(false, true),
    READS(true, false);

    /** The kind of file operation a tool performs, as far as Follow Agent is concerned. */
    public enum Operation {
        READ,
        EDIT,
        /**
         * May read or change files, and the caller cannot tell which: a shell command, an MCP tool
         * call reported as {@code other}, a tool call with no kind. Followed only when the scope
         * follows both, so a scope that excludes one kind never opens a file of that kind.
         */
        UNKNOWN;

        /**
         * The operation of a tool call by its ACP tool kind: {@code edit}, {@code delete} and
         * {@code move} change files; {@code read}, {@code search}, {@code fetch} and {@code think}
         * only look at them; any other kind ({@code execute}, {@code other}) and none is
         * {@link #UNKNOWN}.
         */
        public static @NotNull Operation ofAcpKind(@Nullable String kind) {
            return switch (kind == null ? "" : kind) {
                case "edit", "delete", "move" -> EDIT;
                case "read", "search", "fetch", "think" -> READ;
                default -> UNKNOWN;
            };
        }
    }

    private final boolean followsReads;
    private final boolean followsEdits;

    FollowAgentScope(boolean followsReads, boolean followsEdits) {
        this.followsReads = followsReads;
        this.followsEdits = followsEdits;
    }

    public boolean includes(@NotNull Operation operation) {
        return switch (operation) {
            case READ -> followsReads;
            case EDIT -> followsEdits;
            case UNKNOWN -> followsReads && followsEdits;
        };
    }

    /**
     * The scope stored under {@code value} (the constant's name), or {@code null} when nothing
     * valid is stored, so the caller decides the default and can tell a broken value apart.
     */
    public static @Nullable FollowAgentScope fromStored(@Nullable String value) {
        if (value == null || value.isBlank()) return null;
        for (FollowAgentScope scope : values()) {
            if (scope.name().equals(value)) return scope;
        }
        return null;
    }
}
