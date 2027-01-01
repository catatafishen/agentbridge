package com.github.catatafishen.agentbridge.psi;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Unit tests for {@link ShellLiterals}: what it removes, and where it must stop because it can no
 * longer tell quotes apart.
 */
class ShellLiteralsTest {

    private static String strip(String command) {
        return ShellLiterals.withoutSingleQuotedText(command);
    }

    @Test
    @DisplayName("the content of single-quoted strings is removed and the quotes stay")
    void singleQuotedTextIsRemoved() {
        assertEquals("grep -E '' a.log; echo ''", strip("grep -E ':9648$' a.log; echo '`x`'"));
    }

    @Test
    @DisplayName("a single quote inside double quotes is an ordinary character")
    void singleQuoteInsideDoubleQuotesIsKept() {
        assertEquals("echo \"it's\" ''", strip("echo \"it's\" 'x'"));
    }

    @Test
    @DisplayName("a substitution inside double quotes has quoting rules of its own")
    void substitutionInsideDoubleQuotesIsStripped() {
        assertEquals("n=\"$(ls | grep '') it's\" ''", strip("n=\"$(ls | grep 'a$') it's\" 'b'"));
    }

    @Test
    @DisplayName("an escaped quote opens nothing")
    void escapedQuoteIsNotAQuote() {
        assertEquals("echo \\' `x` \\'", strip("echo \\' `x` \\'"));
        assertEquals("echo \\\" ''", strip("echo \\\" 'x'"));
    }

    @ParameterizedTest
    @DisplayName("text is kept from the point where quotes can no longer be followed")
    @ValueSource(strings = {
        "echo $'a\\'b' 'c'",
        "echo ok # it's 'c'",
        "echo ok;# it's 'c'",
        "echo 'never closed",
        "echo \"$(never closed 'c'",
        "cat <<EOF\nit's 'c'\nEOF",
    })
    void unreadableRestIsKept(String command) {
        assertEquals(command, strip(command));
    }

    @Test
    @DisplayName("a # inside a word does not start a comment")
    void hashInsideWordIsNotAComment() {
        assertEquals("echo a#b ''", strip("echo a#b 'c'"));
    }

    @Test
    @DisplayName("an empty command and a trailing backslash are kept")
    void boundaries() {
        assertEquals("", strip(""));
        assertEquals("echo \\", strip("echo \\"));
    }
}
