package com.github.catatafishen.agentbridge.services.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebSessionContentTest {

    @TempDir
    Path dir;

    @Test
    void noDirectoryMeansNoSession() {
        assertSame(WebSessionContent.NONE, WebSessionContent.read(null));
        assertSame(WebSessionContent.NONE, WebSessionContent.read(dir.resolve("missing")));
    }

    @Test
    void anEmptyDirectoryIsASessionWithoutAPlan() {
        WebSessionContent content = WebSessionContent.read(dir);
        assertTrue(content.available());
        assertNull(content.plan());
        assertTrue(content.todos().isEmpty());
        assertTrue(content.files().isEmpty());
    }

    @Test
    void filesAreListedByRelativePathInOrderWithoutHiddenOnes() throws IOException {
        Files.createDirectories(dir.resolve("files"));
        Files.writeString(dir.resolve("files/b.md"), "bb");
        Files.writeString(dir.resolve("a.json"), "{}");
        Files.createDirectories(dir.resolve(".cache"));
        Files.writeString(dir.resolve(".cache/x"), "x");
        Files.writeString(dir.resolve(".lock"), "");
        WebSessionContent content = WebSessionContent.read(dir);
        assertEquals("a.json", content.files().get(0).path());
        assertEquals("files/b.md", content.files().get(1).path());
        assertEquals(2, content.files().get(1).size());
        assertEquals(2, content.files().size());
    }

    @Test
    void aLongListIsCutAndSaysSo() throws IOException {
        for (int i = 0; i <= WebSessionContent.MAX_FILES; i++) {
            Files.writeString(dir.resolve(String.format("f%03d.txt", i)), "");
        }
        WebSessionContent content = WebSessionContent.read(dir);
        assertEquals(WebSessionContent.MAX_FILES, content.files().size());
        assertTrue(content.filesTruncated());
    }

    @Test
    void aLongPlanIsCutAndSaysSo() throws IOException {
        Files.writeString(dir.resolve("plan.md"), "x".repeat(WebSessionContent.MAX_PLAN_CHARS + 10));
        WebSessionContent content = WebSessionContent.read(dir);
        assertNotNull(content.plan());
        assertEquals(WebSessionContent.MAX_PLAN_CHARS, content.plan().length());
        assertTrue(content.planTruncated());
        assertFalse(content.filesTruncated());
    }
}
