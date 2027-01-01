package com.github.catatafishen.agentbridge.psi;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Unit tests for {@link ShellWorkingDirectory}.
 */
class ShellWorkingDirectoryTest {

    private static List<String> possible(String command) {
        return ShellWorkingDirectory.possible(command, ShellWorkingDirectory.START);
    }

    @ParameterizedTest
    @DisplayName("words that merely contain cd are not directory changes")
    @ValueSource(strings = {"grep abcd file.log", "grep x cdrom.log", "abcd && grep x a.log", "grep x src/cd/a.log"})
    void cdInsideWordsIsNotADirectoryChange(String command) {
        assertFalse(ShellWorkingDirectory.changes(command));
        assertEquals(ShellWorkingDirectory.START, possible(command));
    }

    @ParameterizedTest
    @DisplayName("a leading cd to a literal directory adds it to the starting directory")
    @CsvSource(quoteCharacter = '|', value = {
        "cd logs && ls, logs",
        "cd logs; ls, logs",
        "cd logs&&ls, logs",
        "cd ~/logs && ls, ~/logs",
        "cd /var/log && ls, /var/log",
        "cd 'my logs' && ls, my logs",
        "cd \"my logs\" && ls, my logs",
    })
    void leadingCdIsFollowed(String command, String dir) {
        assertEquals(List.of("", dir), possible(command));
    }

    @ParameterizedTest
    @DisplayName("any other directory change leaves the directory unknown")
    @ValueSource(strings = {
        "cd - && ls",
        "cd -P logs && ls",
        "cd && ls",
        "cd ~bob && ls",
        "cd '~/logs' && ls",
        "cd \"$DIR\" && ls",
        "cd $(pwd) && ls",
        "cd logs || ls",
        "cd logs & ls",
        "cd logs\nls",
        "cd logs && cd .. && ls",
        "cd logs &&cd .. && ls",
        "ls && cd logs && ls",
        "while true; do cd ..; ls; done",
        "pushd logs && ls",
        "(cd logs && ls)",
    })
    void otherChangesAreUnknown(String command) {
        assertEquals(List.of(), possible(command));
    }

    @Test
    @DisplayName("a cd is relative to every directory the command may start in")
    void cdAppliesToEveryStartingDirectory() {
        assertEquals(List.of("", "a", "b", "a/b"),
            ShellWorkingDirectory.possible("cd b && ls", List.of("", "a")));
    }

    @Test
    @DisplayName("an unknown starting directory stays unknown")
    void unknownStartStaysUnknown() {
        assertEquals(List.of(), ShellWorkingDirectory.possible("ls", List.of()));
        assertEquals(List.of(), ShellWorkingDirectory.possible("cd logs && ls", List.of()));
    }
}
