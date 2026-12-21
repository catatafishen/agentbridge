package com.github.catatafishen.agentbridge.psi.tools.file;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MoveFileToolConflictTest {

    private static Predicate<String> existing(String... names) {
        return Set.of(names)::contains;
    }

    @Test
    void moveIntoEmptyDirectoryHasNoConflict() {
        assertNull(MoveFileTool.conflictingName("A.java", null, false, existing()));
    }

    @Test
    void moveOntoFileWithSameNameConflicts() {
        assertEquals("A.java", MoveFileTool.conflictingName("A.java", null, false, existing("A.java")));
    }

    @Test
    void moveAndRenameConflictsWhenTargetNameIsTaken() {
        assertEquals("B.java", MoveFileTool.conflictingName("A.java", "B.java", false, existing("B.java")));
    }

    @Test
    void moveAndRenameConflictsWhenSourceNameIsTakenBecauseMoveRunsBeforeRename() {
        assertEquals("A.java", MoveFileTool.conflictingName("A.java", "B.java", false, existing("A.java")));
    }

    @Test
    void moveIntoOwnDirectoryWithoutRenameIsReportedAsConflict() {
        assertEquals("A.java", MoveFileTool.conflictingName("A.java", null, true, existing("A.java")));
    }

    @Test
    void renameInOwnDirectoryIgnoresTheSourceItself() {
        assertNull(MoveFileTool.conflictingName("A.java", "B.java", true, existing("A.java")));
    }

    @Test
    void renameInOwnDirectoryConflictsWhenTargetNameIsTaken() {
        assertEquals("B.java", MoveFileTool.conflictingName("A.java", "B.java", true, existing("A.java", "B.java")));
    }
}
