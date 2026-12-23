package com.github.catatafishen.agentbridge.ui.side;

import org.jetbrains.annotations.NotNull;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How far an agent's {@code plan.md} has got: its Markdown task items ({@code - [ ]} and
 * {@code - [x]}), counted. Shared by the IDE's Plan tab and the web UI's Activity view.
 *
 * @param done  task items that are checked
 * @param total all task items; zero when the plan has none
 */
public record PlanProgress(int done, int total) {

    private static final Pattern CHECKBOX_LINE = Pattern.compile("^\\s*+[-*]\\s++\\[([ xX])]\\s++.++$");

    public static @NotNull PlanProgress of(@NotNull String markdown) {
        int done = 0;
        int total = 0;
        for (String line : markdown.split("\\R", -1)) {
            Matcher m = CHECKBOX_LINE.matcher(line);
            if (m.matches()) {
                total++;
                if (!" ".equals(m.group(1))) done++;
            }
        }
        return new PlanProgress(done, total);
    }
}
