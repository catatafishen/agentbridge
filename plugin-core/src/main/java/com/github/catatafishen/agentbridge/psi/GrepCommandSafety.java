package com.github.catatafishen.agentbridge.psi;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses a shell command string into the individual {@code grep}/{@code rg} invocations it
 * contains, so callers can decide whether each one is safe to run through {@code run_command}.
 *
 * <p>{@code grep} is restricted because searching files on disk returns stale content — the live
 * text lives in IntelliJ's editor buffers, which {@code search_text}/{@code search_symbols} read.
 * That rationale only applies when grep actually reads project source files. Two shapes are
 * therefore harmless and must not be blocked:
 *
 * <ul>
 *   <li><b>Pipe filters</b> — {@code gh pr checks 913 | grep -Ei "build|analyze"} has no file
 *       operand at all; its input is the previous command's stdout, so there is no file to be
 *       stale about.</li>
 *   <li><b>Files outside the source roots</b> — log files, {@code /tmp} scratch output and
 *       downloaded CI artifacts are never mirrored in an editor buffer.</li>
 * </ul>
 *
 * <p>A leading {@code grep pattern} / {@code rg pattern} with no operand is <em>not</em> treated
 * as a pipe filter: with nothing piped into it, {@code rg} recursively searches the working
 * directory and {@code grep} waits on the terminal, so neither is a safe stdout filter.
 *
 * <p>This class is deliberately pure — no {@code Project}, VFS or PSI access — so the parsing
 * rules can be unit-tested directly. Deciding whether a given path sits inside a source root is
 * the caller's job (see {@link ToolUtils#grepTargetsOnlyOutsideSourceRoots}).
 */
public final class GrepCommandSafety {

    /**
     * Tokens that terminate one command in a pipeline or list. Only {@code |} and {@code |&}
     * connect the previous command's stdout to the next command's stdin; {@code &&}, {@code ||}
     * and {@code ;} merely sequence commands, so a grep after one of them is not a pipe filter.
     */
    private static final Set<String> COMMAND_SEPARATORS = Set.of("|", "|&", "||", "&&", ";");

    private static final Set<String> PIPE_SEPARATORS = Set.of("|", "|&");

    /**
     * Commands that may prefix {@code grep}/{@code rg} without changing what it reads —
     * {@code sudo grep pattern file} and {@code env grep pattern file} still open exactly the
     * file operands that follow. Anything else leading the segment (most importantly
     * {@code xargs}, but also {@code find -exec}, {@code parallel}, etc.) turns stdin into the
     * grep's file operands, so that segment must not be recognised as a grep invocation at all —
     * its "no explicit path operand" shape would otherwise be mistaken for a harmless pipe
     * filter even though it opens whatever paths the wrapper supplies.
     */
    private static final Set<String> SAFE_WRAPPER_COMMANDS = Set.of("sudo", "env");

    /**
     * Flags that consume the following token as their own argument, so that token must not be
     * mistaken for a pattern or a path.
     */
    private static final Set<String> TWO_ARG_FLAGS = Set.of(
        "-e", "-f", "--regexp", "--file",
        "--include", "--exclude", "--exclude-dir", "--include-dir",
        "-A", "-B", "-C", "--after-context", "--before-context", "--context",
        "-m", "--max-count", "--max-depth", "-t", "-T", "--type", "--type-not",
        "-g", "--glob", "--iglob"
    );

    /**
     * Flags that supply the search pattern, meaning the first bare token is already a path.
     */
    private static final Set<String> PATTERN_FLAGS = Set.of("-e", "-f", "--regexp", "--file");

    private GrepCommandSafety() {
    }

    /**
     * A single {@code grep}/{@code rg} invocation found in a command.
     *
     * @param readsPipedStdin whether the previous command pipes its stdout into this one
     * @param paths           explicit file/directory operands, relative ones to the caller's working
     *                        directory; or {@code null} when an operand cannot be placed (a relative
     *                        operand after a directory change that cannot be followed, or a {@code ~user}
     *                        glob), so the invocation must be treated as unsafe rather than guessed at.
     *                        After a leading {@code cd logs}, a relative {@code a.txt} is listed both as
     *                        {@code a.txt} and as {@code logs/a.txt}, because the {@code cd} can fail
     * @param globRoots       for each operand the shell expands, the literal directory it expands under:
     *                        {@code /var/log/idea.[0-9]*.log} can only match files below
     *                        {@code /var/log}, and {@code build/*.xml} only below {@code build}
     */
    public record GrepInvocation(boolean readsPipedStdin, @Nullable List<String> paths,
                                 @NotNull List<String> globRoots) {

        /**
         * A pipe filter consumes the previous command's stdout and never opens a file, so no
         * file can be stale.
         */
        public boolean isPipeFilter() {
            return readsPipedStdin && paths != null && paths.isEmpty() && globRoots.isEmpty();
        }
    }

    /**
     * Returns every {@code grep}/{@code rg} invocation in {@code command}: the top-level ones in
     * order, then those inside {@code $(...)}. An empty list means the command does not invoke
     * grep at all. Commands in text this parser cannot read are not listed; check
     * {@link #hidesCommands(String)} before treating the list as complete.
     */
    public static @NotNull List<GrepInvocation> analyze(@NotNull String command) {
        return analyze(command, ShellWorkingDirectory.START);
    }

    /**
     * @param start the directories {@code command} may start in, see {@link ShellWorkingDirectory}
     */
    private static @NotNull List<GrepInvocation> analyze(@NotNull String command, @NotNull List<String> start) {
        List<String> dirs = ShellWorkingDirectory.possible(command, start);
        List<GrepInvocation> invocations = new ArrayList<>();
        for (CommandSegment segment : splitIntoSegments(tokenizeQuoteAware(command))) {
            int grepIndex = indexOfGrep(segment.tokens());
            if (grepIndex < 0) continue;
            PathArgs args = collectPathArgs(segment.tokens(), grepIndex + 1, dirs);
            invocations.add(new GrepInvocation(segment.fedByPipe(), args.paths(), args.globRoots()));
        }
        // A $(...) still runs, but the tokenizer sees it as part of a word. It inherits the outer
        // working directory, and may change its own.
        for (String inner : commandSubstitutions(command)) {
            invocations.addAll(analyze(inner, dirs));
        }
        return invocations;
    }

    /**
     * Shell text that runs commands {@link #analyze(String)} cannot see: a backtick
     * substitution, {@code eval}, a shell's {@code -c} script, process substitution, ANSI-C
     * quoting ({@code $'...'}, where {@code \'} does not end the quote), and a comment (a
     * {@code )} or quote inside it would be misread).
     */
    private static final Pattern HIDDEN_SYNTAX = Pattern.compile("`|\\$'|[<>]\\(|(?:^|\\s)#");

    /** {@code eval} or a shell command word; a shell only hides commands when given {@code -c}. */
    private static final Pattern EVAL_OR_SHELL = Pattern.compile("(?:^|[\\s;&|(])(eval|(?:ba|z|da|k)?sh)(?=\\s|$)");

    private static final Pattern WORD_FLAG = Pattern.compile("-\\w+");

    /**
     * Returns {@code true} when {@code command} holds shell text that may run commands this
     * parser cannot see (see {@link #HIDDEN_SYNTAX} and {@link #EVAL_OR_SHELL}). Such a command
     * cannot be proven to grep only outside source roots.
     *
     * <p>Single-quoted text is not searched for syntax, because the shell takes it literally. It is
     * still searched for {@link #EVAL_OR_SHELL}: a program such as {@code watch} may run its argument
     * as a script.
     */
    public static boolean hidesCommands(@NotNull String command) {
        if (HIDDEN_SYNTAX.matcher(ShellLiterals.withoutSingleQuotedText(command)).find()) return true;
        Matcher m = EVAL_OR_SHELL.matcher(command);
        while (m.find()) {
            if (m.group(1).equals("eval") || hasScriptFlag(command.substring(m.end()))) return true;
        }
        return false;
    }

    /**
     * Whether the flags leading {@code rest} (the text after a shell command word) include one that
     * ends in {@code c}, alone or combined ({@code -c}, {@code -lc}): the shell then runs the next
     * argument as a script. Scanning stops at the first word that is not a flag.
     */
    private static boolean hasScriptFlag(@NotNull String rest) {
        for (String word : rest.trim().split("\\s+")) {
            if (!WORD_FLAG.matcher(word).matches()) return false;
            if (word.endsWith("c")) return true;
        }
        return false;
    }

    /**
     * Returns the inner command of every {@code $(...)} outside single quotes, e.g.
     * {@code gh api x | grep -c y} for {@code n="$(gh api x | grep -c y)"}. Single-quoted text is
     * literal and skipped, and a backslash-escaped character is never read as a quote. An
     * unterminated substitution ends the scan; the shell rejects such a command as a syntax
     * error, so nothing in it runs.
     */
    static @NotNull List<String> commandSubstitutions(@NotNull String command) {
        List<String> out = new ArrayList<>();
        char quote = 0;
        int i = 0;
        while (i < command.length()) {
            char c = command.charAt(i);
            int next = i + 1;
            if (quote == '\'') {
                if (c == '\'') quote = 0;
            } else if (c == '\\') {
                next = i + 2; // an escaped quote or $ is literal
            } else if (c == '"' || (c == '\'' && quote == 0)) {
                quote = nextQuote(quote, c);
            } else if (startsSubstitution(command, i)) {
                int end = matchingParen(command, i + 1);
                if (end < 0) break;
                out.add(command.substring(i + 2, end));
                next = end + 1;
            }
            i = next;
        }
        return out;
    }

    private static char nextQuote(char quote, char c) {
        if (c == '\'') return '\'';
        return quote == '"' ? 0 : '"';
    }

    static boolean startsSubstitution(@NotNull String s, int i) {
        return s.charAt(i) == '$' && i + 1 < s.length() && s.charAt(i + 1) == '(';
    }

    /**
     * Returns the index of the parenthesis closing the one at {@code open}, or {@code -1} when it is
     * never closed.
     */
    static int matchingParen(@NotNull String s, int open) {
        int depth = 0;
        char quote = 0;
        int i = open;
        while (i < s.length()) {
            char c = s.charAt(i);
            int next = i + 1;
            if (c == '\\' && quote != '\'') {
                next = i + 2; // the escaped character is literal
            } else if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i;
            }
            i = next;
        }
        return -1;
    }

    /**
     * Splits a shell command into tokens, respecting single and double quotes. Unquoted
     * {@code |}, {@code |&}, {@code ||}, {@code &&} and {@code ;} are emitted as tokens of their
     * own, so {@code gh pr checks 1|grep build} splits the same way as the spaced form — shells
     * do not require whitespace around these operators, and the unspaced form is common enough
     * that missing it would keep rejecting pipe filters this class exists to allow.
     *
     * <p>A lone {@code &} is deliberately <em>not</em> an operator here: splitting on it would
     * tear redirections such as {@code 2>&1} apart, and backgrounding a command does not change
     * which files a later grep opens.
     *
     * <p>Backslash escapes inside quotes are not handled — adequate for the simple patterns and
     * paths handled here.
     */
    public static @NotNull List<String> tokenize(@NotNull String command) {
        return tokenizeQuoteAware(command).stream().map(Token::text).toList();
    }

    /**
     * A shell word after quote removal. {@code quoted} records that some part of it was quoted, so
     * it is always a literal word: a quoted {@code '<failure'} pattern is not a redirection and a
     * quoted {@code ';'} is not a command separator, even though their text looks like one.
     */
    private record Token(@NotNull String text, boolean quoted) {
    }

    private static @NotNull List<Token> tokenizeQuoteAware(@NotNull String command) {
        List<Token> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean curQuoted = false;
        char quote = 0;
        int i = 0;
        while (i < command.length()) {
            char c = command.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
                else cur.append(c);
                i++;
            } else if (c == '\'' || c == '"') {
                quote = c;
                curQuoted = true;
                i++;
            } else if (Character.isWhitespace(c)) {
                curQuoted = flushToken(out, cur, curQuoted);
                i++;
            } else {
                String operator = operatorAt(command, i);
                if (operator != null) {
                    curQuoted = flushToken(out, cur, curQuoted);
                    out.add(new Token(operator, false));
                    i += operator.length();
                } else {
                    cur.append(c);
                    i++;
                }
            }
        }
        flushToken(out, cur, curQuoted);
        return out;
    }

    /**
     * Emits the pending token (an empty quoted string such as {@code ""} still counts) and returns
     * the reset quoted flag.
     */
    private static boolean flushToken(@NotNull List<Token> out, @NotNull StringBuilder cur, boolean quoted) {
        if (!cur.isEmpty() || quoted) {
            out.add(new Token(cur.toString(), quoted));
            cur.setLength(0);
        }
        return false;
    }

    /**
     * Returns the command separator starting at {@code index}, or {@code null} when no separator
     * starts there. Longer operators are matched before their prefixes so {@code ||} is never
     * read as two pipes.
     */
    private static @Nullable String operatorAt(@NotNull String command, int index) {
        char c = command.charAt(index);
        if (c == ';') return ";";
        char next = index + 1 < command.length() ? command.charAt(index + 1) : 0;
        if (c == '|') {
            if (next == '&') return "|&";
            if (next == '|') return "||";
            return "|";
        }
        if (c == '&' && next == '&') return "&&";
        return null;
    }

    /**
     * Returns the explicit non-glob path operands of the first {@code grep}/{@code rg} invocation,
     * or an empty list when there are none, when an operand contains a relative glob, or when the
     * command does not invoke grep.
     */
    static @NotNull List<String> firstInvocationPaths(@NotNull String command) {
        List<GrepInvocation> invocations = analyze(command);
        if (invocations.isEmpty()) return List.of();
        List<String> paths = invocations.getFirst().paths();
        return paths != null ? paths : List.of();
    }

    private record CommandSegment(boolean fedByPipe, List<Token> tokens) {
    }

    private static List<CommandSegment> splitIntoSegments(List<Token> tokens) {
        List<CommandSegment> segments = new ArrayList<>();
        List<Token> current = new ArrayList<>();
        boolean fedByPipe = false;
        for (Token token : tokens) {
            if (!token.quoted() && COMMAND_SEPARATORS.contains(token.text())) {
                segments.add(new CommandSegment(fedByPipe, current));
                current = new ArrayList<>();
                fedByPipe = PIPE_SEPARATORS.contains(token.text());
            } else {
                current.add(token);
            }
        }
        segments.add(new CommandSegment(fedByPipe, current));
        return segments;
    }

    /**
     * Returns the index of {@code grep}/{@code rg} when it is the segment's own command —
     * optionally after leading {@link #SAFE_WRAPPER_COMMANDS} — or {@code -1} when the segment
     * does not run grep as its command. A {@code grep}/{@code rg} token found deeper in the
     * segment (e.g. as {@code xargs}'s argument in {@code xargs grep pattern}) is deliberately
     * not matched: {@code xargs} turns lines read from stdin into extra arguments appended after
     * the ones written here, so the invocation's real file operands cannot be determined from
     * the command text alone and must not be treated as empty.
     */
    private static int indexOfGrep(List<Token> tokens) {
        int i = 0;
        while (i < tokens.size() && SAFE_WRAPPER_COMMANDS.contains(tokens.get(i).text().toLowerCase(Locale.ROOT))) {
            i++;
        }
        if (i >= tokens.size()) return -1;
        String token = tokens.get(i).text();
        return token.equalsIgnoreCase("grep") || token.equalsIgnoreCase("rg") ? i : -1;
    }

    private record PathArgs(@Nullable List<String> paths, @NotNull List<String> globRoots) {
    }

    /**
     * Collects the path operands that follow a grep invocation, as seen from each directory in
     * {@code dirs}. Operands the shell expands contribute their {@link #globRoot literal directory}.
     * When {@code dirs} is empty, any relative operand makes the paths {@code null}: it cannot be
     * placed.
     */
    private static @NotNull PathArgs collectPathArgs(List<Token> tokens, int from, @NotNull List<String> dirs) {
        Operands operands = stripFlags(tokens, from);
        List<String> values = operands.values();
        // Without -e, the first operand is the pattern.
        int firstPath = operands.patternConsumed() ? 0 : Math.min(1, values.size());
        List<String> paths = new ArrayList<>();
        List<String> globRoots = new ArrayList<>();
        for (String operand : values.subList(firstPath, values.size())) {
            List<String> places = placesOf(operand, dirs);
            if (places.isEmpty()) return new PathArgs(null, List.of());
            for (String place : places) {
                String root = globRoot(place);
                if (!isExpanded(place)) {
                    paths.add(place);
                } else if (root != null) {
                    globRoots.add(root);
                } else {
                    return new PathArgs(null, List.of());
                }
            }
        }
        return new PathArgs(paths, globRoots);
    }

    private static @NotNull List<String> placesOf(@NotNull String operand, @NotNull List<String> dirs) {
        if (ShellWorkingDirectory.isAbsolute(operand)) return List.of(operand);
        return dirs.stream().map(dir -> ShellWorkingDirectory.resolve(dir, operand)).toList();
    }

    /**
     * Returns the literal directory an operand expands under: the text before the first
     * {@linkplain #EXPANDED_CHARS expanded character}, cut back to the last {@code /}. Glob
     * characters never match {@code /} across that prefix, so every match lies below the returned
     * directory. A relative glob returns a directory relative to the working directory ({@code .}
     * for the directory itself). Returns {@code null} when the directory is not known here: for
     * {@code ~user/...}, and when a {@code ..} after the expanded part can lead out of it.
     */
    static @Nullable String globRoot(@NotNull String operand) {
        if (operand.startsWith("~") && !operand.startsWith("~/")) return null;
        int firstGlob = firstExpandedIndex(operand);
        if (operand.indexOf("..", firstGlob) >= 0) return null;
        int lastSlash = operand.lastIndexOf('/', firstGlob);
        if (operand.startsWith("/")) return lastSlash <= 0 ? "/" : operand.substring(0, lastSlash);
        return lastSlash < 0 ? "." : operand.substring(0, lastSlash);
    }

    /**
     * Returns {@code true} when {@code dir} neither contains nor lies inside any of {@code roots},
     * so a glob expanding below {@code dir} cannot reach a file under one of them.
     */
    public static boolean isClearOf(@NotNull Path dir, @NotNull List<Path> roots) {
        Path normalized = dir.normalize();
        for (Path root : roots) {
            Path r = root.normalize();
            if (r.startsWith(normalized) || normalized.startsWith(r)) return false;
        }
        return true;
    }

    /**
     * Characters that make an operand something other than the file it spells out: globs, a variable
     * or substitution ({@code $f}), a brace list ({@code {src,lib}/A.java}), and the operators
     * {@link #tokenize} leaves attached to a word ({@code src)} closing a subshell, {@code src&}).
     * Whether the character was quoted is not tracked, which at worst widens a literal file name to
     * its directory.
     */
    private static final String EXPANDED_CHARS = "*?[${()&";

    private static int firstExpandedIndex(@NotNull String s) {
        int i = 0;
        while (i < s.length() && EXPANDED_CHARS.indexOf(s.charAt(i)) < 0) i++;
        return i;
    }

    private static boolean isExpanded(@NotNull String s) {
        return firstExpandedIndex(s) < s.length();
    }

    /**
     * Drops option flags and the arguments they consume, leaving the positional operands.
     *
     * @return the operands, plus whether a flag such as {@code -e} already supplied the pattern
     * (in which case the first operand is a path rather than the pattern)
     */
    private static Operands stripFlags(List<Token> tokens, int from) {
        List<String> operands = new ArrayList<>();
        boolean patternConsumed = false;
        boolean skipNext = false;
        for (int i = from; i < tokens.size(); i++) {
            Token word = tokens.get(i);
            String token = word.text();
            if (skipNext) {
                skipNext = false;
            } else if (!word.quoted() && isRedirection(token)) {
                // A redirection names a stream or an output file, never a file grep reads, so it
                // must not be counted as a path operand — `grep -i x a.log 2>&1` searches a.log
                // only. "2>" and "<" with a detached target consume the token after them.
                skipNext = token.endsWith(">") || token.endsWith("<");
            } else if (isFlag(token)) {
                skipNext = TWO_ARG_FLAGS.contains(token);
                patternConsumed |= PATTERN_FLAGS.contains(token);
            } else {
                operands.add(token);
            }
        }
        return new Operands(operands, patternConsumed);
    }

    /**
     * A lone {@code -} means stdin, so it is an operand rather than a flag.
     */
    private static boolean isFlag(String token) {
        return token.startsWith("-") && !token.equals("-");
    }

    /**
     * Recognises the redirection shapes that can follow a grep invocation: {@code >}, {@code >>},
     * {@code 2>}, {@code &>}, {@code 2>&1} and {@code <}, whether or not the target is attached.
     */
    private static boolean isRedirection(String token) {
        return token.indexOf('>') >= 0 || token.startsWith("<");
    }

    private record Operands(List<String> values, boolean patternConsumed) {
    }
}
