package com.github.catatafishen.agentbridge.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PastedFilesTest {

    @Test
    void aFreeNameIsKept(@TempDir Path dir) {
        assertEquals(dir.resolve("screenshot.png"), PastedFiles.uniqueTarget(dir, "screenshot.png"));
    }

    @Test
    void aTakenNameGetsASuffixBeforeTheExtension(@TempDir Path dir) throws Exception {
        Files.createFile(dir.resolve("screenshot.png"));
        assertEquals(dir.resolve("screenshot-1.png"), PastedFiles.uniqueTarget(dir, "screenshot.png"));
    }

    @Test
    void theSuffixCountsUpUntilANameIsFree(@TempDir Path dir) throws Exception {
        Files.createFile(dir.resolve("file.bin"));
        Files.createFile(dir.resolve("file-1.bin"));
        Files.createFile(dir.resolve("file-2.bin"));
        assertEquals(dir.resolve("file-3.bin"), PastedFiles.uniqueTarget(dir, "file.bin"));
    }

    @Test
    void aNameWithoutExtensionGetsTheSuffixAtTheEnd(@TempDir Path dir) throws Exception {
        Files.createFile(dir.resolve("README"));
        assertEquals(dir.resolve("README-1"), PastedFiles.uniqueTarget(dir, "README"));
    }

    @Test
    void unsafeCharactersBecomeUnderscores(@TempDir Path dir) {
        assertEquals(dir.resolve("weird_name__.png"), PastedFiles.uniqueTarget(dir, "weird name?*.png"));
        assertEquals(dir.resolve("_etc_passwd"), PastedFiles.uniqueTarget(dir, "/etc/passwd"));
    }

    @Test
    void aNameThatWouldLeaveTheDirectoryIsReplaced(@TempDir Path dir) {
        assertEquals(dir.resolve("pasted"), PastedFiles.uniqueTarget(dir, ""));
        assertEquals(dir.resolve("pasted"), PastedFiles.uniqueTarget(dir, ".."));
        assertEquals(dir.resolve("pasted"), PastedFiles.uniqueTarget(dir, "."));
    }

    @Test
    void rasterImagesAreRecognisedByExtensionIgnoringCase() {
        assertTrue(PastedFiles.isImage("Photo.JPG"));
        assertTrue(PastedFiles.isImage("shot.webp"));
        assertFalse(PastedFiles.isImage("photo.heic"));
        assertFalse(PastedFiles.isImage("notes.txt"));
    }
}
