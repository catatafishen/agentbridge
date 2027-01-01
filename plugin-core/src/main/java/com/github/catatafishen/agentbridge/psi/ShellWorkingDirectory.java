package com.github.catatafishen.agentbridge.psi;

import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Works out which directories a command's relative operands may refer to, from the command text
 * alone. Directories are prefixes relative to the caller's working directory, whose own prefix is
 * the empty string; an empty list means the directory cannot be told.
 */
final class ShellWorkingDirectory {

    /**
     * The caller's working directory, before a command has changed it.
     */
    static final List<String> START = List.of("");

    /**
     * {@code cd}, {@code pushd} and {@code popd} as command words. ({@code env -C dir grep} needs no entry: a
     * grep behind an {@code env} with flags is not recognised as an invocation, so it is never exempted.)
     */
    private static final Pattern CHANGES_DIRECTORY = Pattern.compile(
        "(?:^|[\\s;&|(])(?:cd|pushd|popd)(?=[\\s;&|)]|$)");

    /**
     * {@code cd <dir>} as the first command, followed by {@code &&} or {@code ;}. The group is the
     * directory as written: single-quoted, double-quoted or bare, without anything the shell expands.
     */
    private static final Pattern LEADING_CD = Pattern.compile(
        "^\\s*+cd\\s++('[^']++'|\"[^\"$`\\\\]++\"|[\\w./~@%+,:=-]++)\\s*+(?:&&|;)");

    private ShellWorkingDirectory() {
    }

    /**
     * Whether {@code command} may change the working directory. Matching is textual, so a {@code cd} inside
     * quoted prose also counts: that only makes relative operands unknown, never wrongly known.
     */
    static boolean changes(@NotNull String command) {
        return CHANGES_DIRECTORY.matcher(command).find();
    }

    /**
     * Returns the directories a relative operand in {@code command} may refer to when the command starts in
     * one of {@code start}.
     *
     * <p>Only one change is followed: {@code cd <literal directory>} as the first command. The starting
     * directories stay in the result, because {@code cd} can fail and what follows a {@code ;} then runs
     * where it started. Any other change gives an empty list: it may sit in a loop, a subshell or a
     * function, so how often it ran before a given operand is not known here.
     */
    static @NotNull List<String> possible(@NotNull String command, @NotNull List<String> start) {
        if (!changes(command)) return start;
        Matcher cd = LEADING_CD.matcher(command);
        if (!cd.find() || changes(command.substring(cd.end()))) return List.of();
        String word = cd.group(1);
        boolean quoted = word.startsWith("'") || word.startsWith("\"");
        String dir = quoted ? word.substring(1, word.length() - 1) : word;
        if (!isLiteralDirectory(dir, quoted)) return List.of();

        List<String> dirs = new ArrayList<>(start);
        for (String from : start) dirs.add(resolve(from, dir));
        return dirs;
    }

    /**
     * {@code cd -} goes to the previous directory and {@code cd -P dir} takes a flag. {@code ~user} names a home
     * that is not known here, and a quoted tilde is a directory of that name rather than the home directory.
     */
    private static boolean isLiteralDirectory(@NotNull String dir, boolean quoted) {
        if (dir.startsWith("-")) return false;
        return !dir.startsWith("~") || (!quoted && isAbsolute(dir));
    }

    /**
     * Returns {@code path} as seen from {@code dir}.
     */
    static @NotNull String resolve(@NotNull String dir, @NotNull String path) {
        return dir.isEmpty() || isAbsolute(path) ? path : dir + "/" + path;
    }

    /**
     * Absolute, or under the user's home ({@code ~}, {@code ~/...}), which the caller expands.
     */
    static boolean isAbsolute(@NotNull String path) {
        return path.startsWith("/") || path.startsWith("~/") || path.equals("~");
    }
}
