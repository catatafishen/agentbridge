package com.github.catatafishen.agentbridge.ui;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * The IDE tab a tool call wrote to or read from, as far as the call's arguments and result identify it.
 * Resolved by {@link ToolTabTargetResolver}; brought into view by {@link ToolTabNavigator}.
 */
public sealed interface ToolTabTarget {

    /**
     * A tab in the Terminal tool window. At least one selector is non-null; {@code terminalId} is the stable
     * handle terminal tools return and wins over the display name.
     */
    record Terminal(@Nullable String terminalId, @Nullable String tabName) implements ToolTabTarget {
    }

    /**
     * A tab in the Run tool window. {@code runId} is the ID {@code run_command} stored on the tab and wins over
     * {@code tabName}, which other tabs may share; it is null for calls that do not report one.
     */
    record RunTab(@Nullable String runId, @NotNull String tabName) implements ToolTabTarget {
    }
}
