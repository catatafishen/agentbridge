package com.github.catatafishen.agentbridge.psi.tools.file;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImageFilesTest {

    @Test
    void supportedExtensionsMapToTheirMimeTypeIgnoringCase() {
        assertEquals("image/png", ImageFiles.mimeTypeOf("shots/page.png"));
        assertEquals("image/jpeg", ImageFiles.mimeTypeOf("a/b.JPG"));
        assertEquals("image/jpeg", ImageFiles.mimeTypeOf("b.jpeg"));
        assertEquals("image/gif", ImageFiles.mimeTypeOf("b.gif"));
        assertEquals("image/webp", ImageFiles.mimeTypeOf("C:\\shots\\b.webp"));
    }

    @Test
    void textAndUnknownFilesAreNotImages() {
        assertNull(ImageFiles.mimeTypeOf("src/Main.java"));
        assertNull(ImageFiles.mimeTypeOf("logo.svg"));
        assertNull(ImageFiles.mimeTypeOf("Makefile"));
    }

    @Test
    void aDotInADirectoryNameIsNotAnExtension() {
        assertNull(ImageFiles.mimeTypeOf("my.png/README"));
    }

    @Test
    void anImageAtTheSizeLimitIsAcceptedAndOneByteMoreIsRefused() {
        assertNull(ImageFiles.checkSize(ImageFiles.MAX_BYTES));
        String error = ImageFiles.checkSize(ImageFiles.MAX_BYTES + 1);
        assertNotNull(error);
        assertTrue(error.startsWith("Error: "), error);
    }

    @Test
    void sizesAreFormattedInReadableUnits() {
        assertEquals("512 B", ImageFiles.formatSize(512));
        assertEquals("1.5 KB", ImageFiles.formatSize(1536));
        assertEquals("2.0 MB", ImageFiles.formatSize(2L * 1024 * 1024));
    }
}
