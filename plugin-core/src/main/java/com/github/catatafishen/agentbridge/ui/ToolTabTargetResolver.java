package com.github.catatafishen.agentbridge.ui;

import com.github.catatafishen.agentbridge.psi.tools.infrastructure.RunCommandTool;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Works out which IDE tab a terminal or run-command tool call used, from its arguments and result text.
 * Pure: no IDE state is read, so a resolved target may no longer exist (see {@link ToolTabNavigator#find}).
 */
public final class ToolTabTargetResolver {

    private static final String TAB_NAME = "tab_name";

    /**
     * {@code run_in_terminal} reports its stable handle on a line of its own ("terminal_id: ...").
     */
    private static final Pattern TERMINAL_ID_LINE = Pattern.compile("^terminal_id: (\\S+)$", Pattern.MULTILINE);

    private static final Pattern RUN_ID_LINE = Pattern.compile(
        "^" + Pattern.quote(RunCommandTool.RUN_ID_PREFIX) + "(\\S+)$", Pattern.MULTILINE);

    private ToolTabTargetResolver() {
    }

    /**
     * @param toolId    the bare tool ID, e.g. {@code run_in_terminal}
     * @param arguments the call's arguments JSON
     * @param result    the call's result text, used when the arguments do not name the terminal
     * @return the target, or {@code null} for other tools and when nothing identifies the tab
     */
    public static @Nullable ToolTabTarget resolve(
        @Nullable String toolId,
        @Nullable String arguments,
        @Nullable String result
    ) {
        if (toolId == null) return null;
        JsonObject args = parseObject(arguments);
        return switch (toolId) {
            case "run_in_terminal", "read_terminal_output", "write_terminal_input" -> terminal(args, result);
            case "run_command" -> runCommand(args, result);
            case "read_run_output" -> {
                String tabName = string(args, TAB_NAME);
                yield tabName == null ? null : new ToolTabTarget.RunTab(null, tabName);
            }
            default -> null;
        };
    }

    private static @Nullable ToolTabTarget terminal(@Nullable JsonObject args, @Nullable String result) {
        String terminalId = string(args, "terminal_id");
        if (terminalId == null && result != null) {
            Matcher matcher = TERMINAL_ID_LINE.matcher(result);
            if (matcher.find()) terminalId = matcher.group(1);
        }
        String tabName = string(args, TAB_NAME);
        if (terminalId == null && tabName == null) return null;
        return new ToolTabTarget.Terminal(terminalId, tabName);
    }

    private static @Nullable ToolTabTarget runCommand(@Nullable JsonObject args, @Nullable String result) {
        String command = string(args, "command");
        if (command == null) return null;
        return new ToolTabTarget.RunTab(
            lastRunId(result), RunCommandTool.runTabTitle(string(args, "title"), command));
    }

    /**
     * The tool writes the run ID as the result's last line; taking the last match keeps a command that prints a
     * look-alike line from redirecting the link.
     */
    private static @Nullable String lastRunId(@Nullable String result) {
        if (result == null) return null;
        Matcher matcher = RUN_ID_LINE.matcher(result);
        String runId = null;
        while (matcher.find()) runId = matcher.group(1);
        return runId;
    }

    private static @Nullable JsonObject parseObject(@Nullable String json) {
        if (json == null || json.isBlank()) return null;
        try {
            JsonElement element = JsonParser.parseString(json);
            return element.isJsonObject() ? element.getAsJsonObject() : null;
        } catch (JsonParseException e) {
            return null;
        }
    }

    private static @Nullable String string(@Nullable JsonObject args, @NotNull String key) {
        if (args == null) return null;
        JsonElement value = args.get(key);
        if (value == null || !value.isJsonPrimitive()) return null;
        String text = value.getAsString();
        return text.isBlank() ? null : text;
    }
}
