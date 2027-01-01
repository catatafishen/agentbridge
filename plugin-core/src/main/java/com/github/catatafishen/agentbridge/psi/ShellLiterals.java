package com.github.catatafishen.agentbridge.psi;

import org.jetbrains.annotations.NotNull;

/**
 * Removes the text a shell takes literally from a command, so that a scan for shell syntax does not
 * mistake it for syntax: the {@code $'} in {@code grep -E ':9648$'} is a regex anchor and a closing
 * quote, not the start of an ANSI-C string.
 */
final class ShellLiterals {

    private final String command;
    private final StringBuilder out = new StringBuilder();
    private int pos;

    private ShellLiterals(@NotNull String command) {
        this.command = command;
    }

    /**
     * Returns {@code command} with the content of every plain single-quoted string removed, leaving
     * {@code ''}. All other text is kept, including double-quoted text, which the shell expands.
     *
     * <p>Where this scan cannot follow the quotes, the rest of the command is returned unchanged,
     * so a quote it misread never removes text the shell would run: from an ANSI-C string
     * ({@code $'...'}), a comment, or an unterminated quote or {@code $(...)} on, and for the whole
     * command when it holds a heredoc, whose body has quotes of its own.
     */
    static @NotNull String withoutSingleQuotedText(@NotNull String command) {
        if (command.contains("<<")) return command;
        return new ShellLiterals(command).strip();
    }

    private @NotNull String strip() {
        boolean doubleQuoted = false;
        while (pos < command.length()) {
            char c = command.charAt(pos);
            if (c == '\\') {
                keepUntil(pos + 2); // the escaped character is literal, so it opens no quote
            } else if (c == '"') {
                doubleQuoted = !doubleQuoted;
                keepUntil(pos + 1);
            } else if (doubleQuoted) {
                keepDoubleQuoted();
            } else {
                stripUnquoted(c);
            }
        }
        return out.toString();
    }

    /**
     * Inside double quotes a single quote is an ordinary character, except within {@code $(...)},
     * which starts over with quoting rules of its own.
     */
    private void keepDoubleQuoted() {
        if (!GrepCommandSafety.startsSubstitution(command, pos)) {
            keepUntil(pos + 1);
            return;
        }
        int close = GrepCommandSafety.matchingParen(command, pos + 1);
        if (close < 0) {
            keepUntil(command.length());
            return;
        }
        out.append("$(").append(withoutSingleQuotedText(command.substring(pos + 2, close)));
        pos = close;
        keepUntil(close + 1);
    }

    private void stripUnquoted(char c) {
        if (c == '#' && startsWord()) {
            keepUntil(command.length());
        } else if (c == '\'') {
            stripSingleQuoted();
        } else {
            keepUntil(pos + 1);
        }
    }

    private void stripSingleQuoted() {
        boolean ansiC = pos > 0 && command.charAt(pos - 1) == '$';
        int close = command.indexOf('\'', pos + 1);
        if (ansiC || close < 0) {
            keepUntil(command.length());
            return;
        }
        out.append("''");
        pos = close + 1;
    }

    private boolean startsWord() {
        return pos == 0 || Character.isWhitespace(command.charAt(pos - 1))
            || ";&|()".indexOf(command.charAt(pos - 1)) >= 0;
    }

    private void keepUntil(int end) {
        int bounded = Math.min(end, command.length());
        out.append(command, pos, bounded);
        pos = bounded;
    }
}
