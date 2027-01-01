package com.github.catatafishen.agentbridge.psi;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link GrepCommandSafety}, the pure parser behind the {@code run_command}
 * grep restriction.
 *
 * <p>Regression coverage for issue #961: piped {@code grep} was rejected even though it never
 * touches the filesystem, and a {@code grep} whose file operand lived in {@code /tmp} was
 * rejected because the operand scan ran past the pipe into the rest of the pipeline and
 * collected {@code |}, {@code grep} and {@code tail} as if they were paths.
 */
class GrepCommandSafetyTest {

    /**
     * Regression coverage for issue #1362: grep over rotated IDE logs
     * ({@code /home/u/.cache/.../log/idea.[0-9]*.log}) was rejected because every glob was treated as
     * unknowable, although an absolute glob can only expand below its literal directory.
     */
    @Nested
    @DisplayName("globs and the working directory")
    class GlobsAndWorkingDirectory {

        @Test
        @DisplayName("an absolute glob contributes its literal directory instead of making the paths unknown")
        void absoluteGlobYieldsItsDirectory() {
            GrepCommandSafety.GrepInvocation found = GrepCommandSafety.analyze(
                "grep -h -E \"x|y\" /home/u/log/idea.log /home/u/log/idea.[0-9]*.log | cut -c1-400").getFirst();

            assertEquals(List.of("/home/u/log/idea.log"), found.paths());
            assertEquals(List.of("/home/u/log"), found.globRoots());
            assertFalse(found.isPipeFilter());
        }

        @Test
        @DisplayName("the glob root stops at the last slash before the first glob character")
        void globRootStopsBeforeTheGlobSegment() {
            assertEquals("/var/log", GrepCommandSafety.globRoot("/var/log/app-*/today.log"));
            assertEquals("/var/log", GrepCommandSafety.globRoot("/var/log/?.log"));
        }

        @Test
        @DisplayName("a glob directly under the filesystem root has root as its directory")
        void globUnderRootYieldsRoot() {
            assertEquals("/", GrepCommandSafety.globRoot("/*.log"));
        }

        @Test
        @DisplayName("a home-relative glob keeps the tilde for the caller to expand")
        void homeGlobKeepsTilde() {
            assertEquals("~/logs", GrepCommandSafety.globRoot("~/logs/*.log"));
            assertEquals("~", GrepCommandSafety.globRoot("~/*"));
        }

        @Test
        @DisplayName("a relative glob roots at its directory under the working directory")
        void relativeGlobRootsUnderWorkingDirectory() {
            assertEquals("logs", GrepCommandSafety.globRoot("logs/*.log"));
            assertEquals("plugin-core/build/test-results/test",
                GrepCommandSafety.globRoot("plugin-core/build/test-results/test/*.xml"));
            assertEquals(".", GrepCommandSafety.globRoot("*.java"));
        }

        @Test
        @DisplayName("a ~user glob cannot be placed")
        void otherUsersHomeGlobHasNoRoot() {
            assertNull(GrepCommandSafety.globRoot("~bob/*.log"));
            assertNull(GrepCommandSafety.analyze("grep x ~bob/*.log").getFirst().paths());
        }

        /**
         * Regression: {@code grep -l "<failure" plugin-core/build/test-results/test/*.xml} was rejected because
         * every relative glob was treated as unknowable, although run_command always starts in the project base.
         */
        @Test
        @DisplayName("relative globs contribute their directory when the command does not change directory")
        void relativeGlobsAreKnownInTheStartingDirectory() {
            GrepCommandSafety.GrepInvocation found = GrepCommandSafety.analyze(
                "grep -l \"<failure\" plugin-core/build/test-results/test/*.xml | xargs -n1 basename").getFirst();

            assertEquals(List.of(), found.paths());
            assertEquals(List.of("plugin-core/build/test-results/test"), found.globRoots());
        }

        @ParameterizedTest
        @DisplayName("after a directory change that cannot be followed, relative operands cannot be placed")
        @ValueSource(strings = {
            "pushd src && grep x Main.java",
            "(cd src && grep x Main.java)",
            "cd \"$DIR\" && grep x Main.java",
            "ls; cd src; grep x Main.java",
        })
        void directoryChangeMakesRelativeOperandsUnknown(String command) {
            assertNull(GrepCommandSafety.analyze(command).getFirst().paths());
        }

        /**
         * Regression coverage for issue #1420: a grep for a file in scratch space was rejected because any
         * {@code cd} made every relative operand unknown.
         */
        @Test
        @DisplayName("after a leading cd, a relative operand is placed in both directories it can name")
        void leadingCdPlacesRelativeOperandsInBothDirectories() {
            GrepCommandSafety.GrepInvocation found = GrepCommandSafety.analyze(
                "cd .agent-work/dumps && jstack 1 > a.txt 2>&1; grep -c -i blobkeep a.txt").getFirst();

            assertEquals(List.of("a.txt", ".agent-work/dumps/a.txt"), found.paths(),
                "the cd can fail, and the grep after ';' then runs in the starting directory");
        }

        @Test
        @DisplayName("after a leading cd, a relative glob expands under both directories")
        void leadingCdPlacesRelativeGlobsInBothDirectories() {
            GrepCommandSafety.GrepInvocation found =
                GrepCommandSafety.analyze("cd src && grep x *.java").getFirst();

            assertEquals(List.of(), found.paths());
            assertEquals(List.of(".", "src"), found.globRoots());
        }

        @ParameterizedTest
        @DisplayName("an operand the shell rewrites counts as its directory, not as the file it spells out")
        @ValueSource(strings = {
            "f=src/A.java; grep x $f",
            "f=src/A.java; grep x \"$f\"",
            "grep x {src,lib}/A.java",
            "(echo ok; grep -r x src)",
            "grep -r x src&",
        })
        void rewrittenOperandIsNotAFile(String command) {
            GrepCommandSafety.GrepInvocation found = GrepCommandSafety.analyze(command).getFirst();

            assertEquals(List.of(), found.paths());
            assertEquals(List.of("."), found.globRoots());
        }

        @Test
        @DisplayName("a variable file name in a literal directory expands below that directory")
        void variableFileNameKeepsItsLiteralDirectory() {
            assertEquals(List.of("/tmp/ci"),
                GrepCommandSafety.analyze("grep x /tmp/ci/$run.log").getFirst().globRoots());
        }

        @Test
        @DisplayName("a glob that climbs out of its directory cannot be placed")
        void climbingGlobHasNoRoot() {
            assertNull(GrepCommandSafety.globRoot("logs/*/../../src/A.java"));
            assertEquals("../logs", GrepCommandSafety.globRoot("../logs/*.log"),
                "a .. before the glob is part of the literal directory");
        }

        @ParameterizedTest
        @DisplayName("a grep behind env with a directory flag is not an invocation, so it is never exempted")
        @ValueSource(strings = {"env -C src grep x Main.java", "env --chdir=src grep x Main.java"})
        void envChdirIsNotAnInvocation(String command) {
            assertTrue(GrepCommandSafety.analyze(command).isEmpty());
        }

        @Test
        @DisplayName("a substitution inherits the outer directory change")
        void substitutionInheritsDirectoryChange() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("cd src && n=$(grep -c x Main.java)");

            assertEquals(List.of("Main.java", "src/Main.java"), found.getLast().paths());
        }

        @Test
        @DisplayName("a directory change inside a substitution makes its own operands unknown")
        void directoryChangeInsideSubstitution() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("echo $(cd src && grep -c x Main.java)");

            assertNull(found.getLast().paths());
        }

        @Test
        @DisplayName("absolute operands stay known after a directory change")
        void absoluteOperandsSurviveDirectoryChange() {
            GrepCommandSafety.GrepInvocation found =
                GrepCommandSafety.analyze("cd /tmp && grep x /var/log/a.log /var/log/*.gz").getFirst();

            assertEquals(List.of("/var/log/a.log"), found.paths());
            assertEquals(List.of("/var/log"), found.globRoots());
        }

        @Test
        @DisplayName("a directory is clear only when it neither contains nor lies inside a source root")
        void clearOfSourceRoots() {
            List<java.nio.file.Path> roots = List.of(java.nio.file.Path.of("/home/u/proj/src"));

            assertTrue(GrepCommandSafety.isClearOf(java.nio.file.Path.of("/home/u/log"), roots));
            assertFalse(GrepCommandSafety.isClearOf(java.nio.file.Path.of("/home/u"), roots),
                "an ancestor of a source root can expand into it");
            assertFalse(GrepCommandSafety.isClearOf(java.nio.file.Path.of("/home/u/proj/src/main"), roots),
                "a directory inside a source root is source");
            assertFalse(GrepCommandSafety.isClearOf(java.nio.file.Path.of("/home/u/log/../proj"), roots),
                "the directory is normalized before comparing");
        }
    }

    @Nested
    @DisplayName("hidden commands")
    class HiddenCommands {

        @ParameterizedTest
        @DisplayName("text that runs commands the parser cannot see is flagged")
        @ValueSource(strings = {
            "bash -c 'grep x src/A.java'",
            "bash -lc 'grep x src/A.java'",
            "sh -x -c 'grep x src/A.java'",
            "echo ok; zsh -c 'grep x src/A.java'",
            "eval grep x src/A.java",
            "echo `grep x src/A.java`",
            "cat <(grep x src/A.java)",
            "echo $'a\\'b'",
            "echo ok # ) grep x src/A.java",
        })
        void hiddenCommandsAreFlagged(String command) {
            assertTrue(GrepCommandSafety.hidesCommands(command), command);
        }

        @ParameterizedTest
        @DisplayName("a shell without -c, or a word merely containing 'sh' or 'eval', is not flagged")
        @ValueSource(strings = {
            "bash script.sh",
            "sh -x script.sh",
            "zsh --login",
            "bash",
            "evaluate --sh -c",
            "gh pr checks 1 | grep -i build",
        })
        void plainCommandsAreNotFlagged(String command) {
            assertFalse(GrepCommandSafety.hidesCommands(command), command);
        }

        /**
         * Regression coverage for issue #1424: the end anchor and closing quote of a single-quoted regex were
         * read as the start of an ANSI-C string, so a grep that only filtered piped output was rejected.
         */
        @Test
        @DisplayName("a single-quoted regex ending in $ keeps the pipe filter")
        void endAnchorBeforeClosingQuoteIsNotFlagged() {
            String command = "echo a:9648 | grep -E ':9648$'; touch .agent-work/x.txt";

            assertFalse(GrepCommandSafety.hidesCommands(command));
            List<GrepCommandSafety.GrepInvocation> found = GrepCommandSafety.analyze(command);
            assertEquals(1, found.size());
            assertTrue(found.getFirst().isPipeFilter());
        }

        @ParameterizedTest
        @DisplayName("single quotes do not hide a command that still runs")
        @ValueSource(strings = {
            "echo 'a$' `grep x src/A.java`",
            "echo \"it's `grep x src/A.java` isn't\"",
            "watch 'ls; eval grep x src/A.java'",
            "sh -c 'grep x src/A.java'",
            "echo \\'; cat <(grep x src/A.java); echo \\'",
        })
        void singleQuotesDoNotHideRunningCommands(String command) {
            assertTrue(GrepCommandSafety.hidesCommands(command), command);
        }
    }

    @Nested
    @DisplayName("pipe filters")
    class PipeFilters {

        @Test
        @DisplayName("grep filtering piped stdout is a pipe filter")
        void pipedGrepIsPipeFilter() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("gh pr checks 913 | grep -Ei \"build|analyze\"");

            assertEquals(1, found.size());
            assertTrue(found.getFirst().isPipeFilter());
        }

        @Test
        @DisplayName("a quoted pattern containing a pipe character is not a separator")
        void quotedPipeInPatternIsNotASeparator() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("gh pr checks 913 | grep -Ei \"build|analyze\"");

            assertEquals(List.of(), found.getFirst().paths());
        }

        @Test
        @DisplayName("stderr redirection before the pipe does not hide the pipe")
        void stderrRedirectBeforePipeStillPipes() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("gh pr checks 913 2>&1 | grep -i build");

            assertTrue(found.getFirst().isPipeFilter());
        }

        @Test
        @DisplayName("every grep in a multi-stage pipeline is reported")
        void multiStagePipelineReportsEveryGrep() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("grep -i error /tmp/ci.log | grep -v McpHttpServer | tail -40");

            assertEquals(2, found.size());
            assertEquals(List.of("/tmp/ci.log"), found.getFirst().paths(),
                "operand scan must stop at the pipe instead of swallowing the rest of the pipeline");
            assertTrue(found.get(1).isPipeFilter());
        }

        @ParameterizedTest
        @DisplayName("only | and |& feed stdin — && , || and ; merely sequence commands")
        @ValueSource(strings = {"ls && grep pattern", "ls || grep pattern", "ls ; grep pattern"})
        void sequencingOperatorsDoNotPipe(String command) {
            assertFalse(GrepCommandSafety.analyze(command).getFirst().isPipeFilter());
        }

        @Test
        @DisplayName("|& feeds stdin")
        void pipeWithStderrFeedsStdin() {
            assertTrue(GrepCommandSafety.analyze("ls |& grep pattern").getFirst().isPipeFilter());
        }

        @Test
        @DisplayName("a quoted pattern that looks like a redirection is still the pattern (#1134)")
        void quotedRedirectionLookingPatternIsNotARedirection() {
            assertEquals(List.of("plugin-core/build/test-results/test"),
                GrepCommandSafety.analyze("grep -R -n '<failure' plugin-core/build/test-results/test | head -20")
                    .getFirst().paths(),
                "'<failure' is the pattern, so the build directory stays the only path operand");
            assertEquals(List.of("/tmp/ci.log"),
                GrepCommandSafety.analyze("grep \"a>b\" /tmp/ci.log").getFirst().paths());
        }

        @Test
        @DisplayName("redirections after grep are not path operands")
        void redirectionsAreNotPaths() {
            assertEquals(List.of("/tmp/ci.log"),
                GrepCommandSafety.analyze("grep TODO /tmp/ci.log > out.txt").getFirst().paths(),
                "the redirection target is written, not searched");
            assertEquals(List.of("/tmp/ci.log"),
                GrepCommandSafety.analyze("grep TODO /tmp/ci.log 2> /dev/null").getFirst().paths(),
                "a detached redirection target must be consumed with its operator");
        }

        @Test
        @DisplayName("a leading grep with no operand is not a pipe filter")
        void leadingGrepWithoutOperandIsNotPipeFilter() {
            // Nothing is piped in: rg walks the working directory and grep waits on the terminal.
            assertFalse(GrepCommandSafety.analyze("rg pattern").getFirst().isPipeFilter());
            assertFalse(GrepCommandSafety.analyze("grep pattern").getFirst().isPipeFilter());
        }
    }

    /**
     * Shells do not require whitespace around {@code |}, {@code &&} and friends. Splitting on
     * whitespace alone left {@code cmd|grep foo} as the single token {@code cmd|grep}, which no
     * longer looked like a grep at all — so the pipe-filter exemption never applied and the
     * command was rejected.
     */
    @Nested
    @DisplayName("unspaced separators")
    class UnspacedSeparators {

        @Test
        @DisplayName("an unspaced pipe still makes grep a pipe filter")
        void unspacedPipeIsPipeFilter() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("gh pr checks 963|grep -i build");

            assertEquals(1, found.size());
            assertTrue(found.getFirst().isPipeFilter());
        }

        @Test
        @DisplayName("an unspaced |& still makes grep a pipe filter")
        void unspacedPipeWithStderrIsPipeFilter() {
            assertTrue(GrepCommandSafety.analyze("ls|&grep pattern").getFirst().isPipeFilter());
        }

        @ParameterizedTest
        @DisplayName("unspaced sequencing operators are found but do not feed stdin")
        @ValueSource(strings = {"ls&&grep pattern", "ls||grep pattern", "ls;grep pattern"})
        void unspacedSequencingOperatorsDoNotPipe(String command) {
            List<GrepCommandSafety.GrepInvocation> found = GrepCommandSafety.analyze(command);

            assertEquals(1, found.size(), "grep must still be found: " + command);
            assertFalse(found.getFirst().isPipeFilter());
        }

        @Test
        @DisplayName("|| is read as one separator, not as two pipes")
        void doublePipeIsNotTwoPipes() {
            assertFalse(GrepCommandSafety.analyze("ls||grep pattern").getFirst().isPipeFilter());
        }

        @Test
        @DisplayName("operand scan stops at an unspaced pipe")
        void operandScanStopsAtUnspacedPipe() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("grep -i error /tmp/ci.log|grep -v McpHttpServer");

            assertEquals(2, found.size());
            assertEquals(List.of("/tmp/ci.log"), found.getFirst().paths());
            assertTrue(found.get(1).isPipeFilter());
        }

        @Test
        @DisplayName("a pipe inside quotes is still part of the pattern")
        void quotedPipeIsNotASeparator() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("grep -Ei \"build|analyze\" /tmp/ci.log");

            assertEquals(1, found.size(), "the quoted pipe must not split the command");
            assertEquals(List.of("/tmp/ci.log"), found.getFirst().paths());
        }

        @Test
        @DisplayName("a lone & is left attached so redirections survive")
        void loneAmpersandDoesNotSplitRedirections() {
            // 2>&1 must stay one token; splitting on the bare & would leave a stray "1" operand.
            assertEquals(List.of("/tmp/ci.log"),
                GrepCommandSafety.analyze("grep -i error /tmp/ci.log 2>&1").getFirst().paths());
            assertTrue(GrepCommandSafety.analyze("gh run view 1 2>&1|grep -i error")
                .getFirst().isPipeFilter());
        }
    }

    @Nested
    @DisplayName("path operands")
    class PathOperands {

        @Test
        @DisplayName("a single file operand is collected")
        void singleFileOperand() {
            assertEquals(List.of("file.log"),
                GrepCommandSafety.analyze("grep ERROR file.log").getFirst().paths());
        }

        @Test
        @DisplayName("multiple file operands are collected")
        void multipleFileOperands() {
            assertEquals(List.of("a.log", "b.log"),
                GrepCommandSafety.analyze("grep TODO a.log b.log").getFirst().paths());
        }

        @Test
        @DisplayName("single-argument flags are not mistaken for operands")
        void singleArgumentFlagsIgnored() {
            assertEquals(List.of("notes.md"),
                GrepCommandSafety.analyze("grep -i -n PATTERN notes.md").getFirst().paths());
        }

        @Test
        @DisplayName("two-argument flags consume their argument")
        void twoArgumentFlagsConsumeTheirArgument() {
            assertEquals(List.of("file.txt"),
                GrepCommandSafety.analyze("grep -A 3 -B 2 -e foo file.txt").getFirst().paths());
        }

        @Test
        @DisplayName("a glob operand yields its directory instead of a path; the caller checks the directory")
        void globOperandYieldsItsDirectory() {
            GrepCommandSafety.GrepInvocation found = GrepCommandSafety.analyze("grep PATTERN *.java").getFirst();
            assertEquals(List.of(), found.paths());
            assertEquals(List.of("."), found.globRoots());
        }

        @Test
        @DisplayName("rg is recognised the same as grep")
        void ripgrepIsRecognised() {
            assertEquals(List.of("logs/build.log"),
                GrepCommandSafety.analyze("rg --no-heading TODO logs/build.log").getFirst().paths());
        }

        @Test
        @DisplayName("a grep behind sudo is still found")
        void sudoPrefixedGrepIsFound() {
            assertEquals(List.of("file.log"),
                GrepCommandSafety.analyze("sudo grep PATTERN file.log").getFirst().paths());
        }

        @Test
        @DisplayName("a grep behind env is still found")
        void envPrefixedGrepIsFound() {
            assertEquals(List.of("file.log"),
                GrepCommandSafety.analyze("env grep PATTERN file.log").getFirst().paths());
        }
    }

    @Nested
    @DisplayName("wrapper commands that consume stdin as arguments")
    class StdinConsumingWrappers {

        @Test
        @DisplayName("grep behind xargs is not recognised as a grep invocation at all")
        void xargsGrepIsNotAnInvocation() {
            // xargs turns the piped-in lines into extra arguments appended after "PATTERN", so
            // this is not the harmless "no operand at all" shape isPipeFilter() exists for — it
            // opens whatever paths xargs supplies. Since the real operands cannot be determined
            // from the command text, the segment must not be reported as a grep invocation.
            assertEquals(List.of(),
                GrepCommandSafety.analyze("find . -name '*.log' | xargs grep PATTERN"));
        }

        @Test
        @DisplayName("grep behind xargs with -I is not recognised as a grep invocation")
        void xargsWithReplacementGrepIsNotAnInvocation() {
            assertEquals(List.of(),
                GrepCommandSafety.analyze("cat filelist.txt | xargs -I{} grep PATTERN {}"));
        }
    }

    @Test
    @DisplayName("a command without grep yields no invocations")
    void commandWithoutGrepYieldsNothing() {
        assertEquals(List.of(), GrepCommandSafety.analyze("cat file.txt"));
    }

    @Test
    @DisplayName("an empty command yields no invocations")
    void emptyCommandYieldsNothing() {
        assertEquals(List.of(), GrepCommandSafety.analyze(""));
    }

    // Regression coverage for issue #975: a $(...) inside double quotes still runs, but the
    // tokenizer reads the whole quoted word as one token and never saw the grep inside it.
    @Nested
    @DisplayName("double-quoted command substitutions")
    class QuotedCommandSubstitutions {

        @Test
        @DisplayName("a pipe filter inside \"$(...)\" is found and is a pipe filter")
        void pipeFilterInsideQuotedSubstitution() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("n=\"$(gh api repos/o/r/issues/1 --jq .body | grep -c x)\"");
            assertEquals(1, found.size());
            assertTrue(found.getFirst().isPipeFilter());
        }

        @Test
        @DisplayName("a quoted pattern inside \"$(...)\" keeps the pipe filter")
        void quotedPatternInsideQuotedSubstitution() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("n=\"$(gh api x --jq '.body' | grep -c \"a b\")\"");
            assertEquals(1, found.size());
            assertTrue(found.getFirst().isPipeFilter());
        }

        @Test
        @DisplayName("a file grep inside \"$(...)\" keeps its path operand")
        void fileGrepInsideQuotedSubstitutionKeepsPath() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("n=\"$(grep -c foo src/Main.java)\"");
            assertEquals(1, found.size());
            assertFalse(found.getFirst().isPipeFilter());
            assertEquals(List.of("src/Main.java"), found.getFirst().paths());
        }

        @Test
        @DisplayName("a nested \"$(...)\" inside a quoted substitution is found")
        void nestedQuotedSubstitution() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("echo \"$(echo \"$(grep -r foo src)\")\"");
            assertEquals(1, found.size());
            assertEquals(List.of("src"), found.getFirst().paths());
        }

        @Test
        @DisplayName("a safe quoted filter does not exempt a second quoted source grep")
        void mixedQuotedSubstitutionsKeepSourceGrep() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("echo \"$(printf x | grep x)\" \"$(grep foo src/Main.java)\"");
            assertEquals(2, found.size());
            assertTrue(found.getFirst().isPipeFilter());
            assertEquals(List.of("src/Main.java"), found.get(1).paths());
        }

        @ParameterizedTest
        @DisplayName("a safe quoted filter must not hide another source grep in executable shell text")
        @ValueSource(strings = {
            "echo \"$(printf x | grep x)\" \"`grep foo src/Main.java`\"",
            "echo \"$(printf x | grep x)\"; bash -c 'grep foo src/Main.java'",
            "echo \"$(printf x | grep x; echo $(grep foo src/Main.java))\""
        })
        void mixedExecutableCommandsAreNotOnlyPipeFilters(String command) {
            assertFalse(looksLikeOnlyPipeFilters(command), command);
        }

        @Test
        @DisplayName("an uncommented parenthesis closes its own substitution")
        void separateSubstitutionsKeepSourceGrep() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("echo \"$(printf x | grep x)$(grep foo src/Main.java)\"");
            assertEquals(2, found.size());
            assertTrue(found.getFirst().isPipeFilter());
            assertEquals(List.of("src/Main.java"), found.get(1).paths());
        }

        @Test
        @DisplayName("a parenthesis in a comment does not hide the source grep after the comment")
        void commentParenthesisDoesNotExemptSourceGrep() {
            String command = "echo \"$(printf x | grep x; # )\ntrue; grep foo src/Main.java\n)\"";
            assertFalse(looksLikeOnlyPipeFilters(command), command);
        }

        @Test
        @DisplayName("a pipe filter with no trailing comment remains safe")
        void pipeFilterWithoutCommentRemainsSafe() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("echo \"$(printf x | grep x)\"");
            assertEquals(1, found.size());
            assertTrue(found.getFirst().isPipeFilter());
        }

        @Test
        @DisplayName("an unquoted $(...) is read too")
        void unquotedSubstitutionKeepsSourceGrep() {
            assertTrue(GrepCommandSafety.analyze("ls | grep x; echo $(grep foo src/Main.java)").stream()
                .anyMatch(inv -> List.of("src/Main.java").equals(inv.paths())));
        }

        @ParameterizedTest
        @DisplayName("ordinary commands are not marked as hiding commands")
        @ValueSource(strings = {
            "n=\"$(gh api repos/o/r/issues/1 --jq .body | grep -c x)\"",
            "gh pr checks 5 | grep '#123'",
            "echo $# | grep 1",
            "ls | grep shell"
        })
        void ordinaryCommandsDoNotHideCommands(String command) {
            assertFalse(GrepCommandSafety.hidesCommands(command), command);
        }

        /** What grepTargetsOnlyOutsideSourceRoots would exempt, before it checks any path. */
        private static boolean looksLikeOnlyPipeFilters(String command) {
            List<GrepCommandSafety.GrepInvocation> found = GrepCommandSafety.analyze(command);
            return !GrepCommandSafety.hidesCommands(command) && !found.isEmpty()
                && found.stream().allMatch(GrepCommandSafety.GrepInvocation::isPipeFilter);
        }

        @Test
        @DisplayName("an escaped quote does not hide the substitution after it")
        void escapedQuoteDoesNotEndTheQuotedWord() {
            List<GrepCommandSafety.GrepInvocation> found =
                GrepCommandSafety.analyze("echo \"\\\"$(grep -r foo src)\"");
            assertEquals(1, found.size());
            assertEquals(List.of("src"), found.getFirst().paths());
        }

        @Test
        @DisplayName("$(...) inside single quotes is literal text, not a command")
        void singleQuotedSubstitutionIsLiteral() {
            assertEquals(List.of(), GrepCommandSafety.commandSubstitutions("n='$(ls | grep x)'"));
        }

        @Test
        @DisplayName("an unterminated quoted substitution yields nothing")
        void unterminatedQuotedSubstitution() {
            assertEquals(List.of(), GrepCommandSafety.commandSubstitutions("n=\"$(ls | grep x\""));
        }
    }
}
