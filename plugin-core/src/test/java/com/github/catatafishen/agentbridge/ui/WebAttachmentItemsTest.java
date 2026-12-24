package com.github.catatafishen.agentbridge.ui;

import com.github.catatafishen.agentbridge.services.web.WebPromptRoutes;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class WebAttachmentItemsTest {

    private static final Path DIR = Path.of("/storage/pastes").toAbsolutePath();

    @Test
    void anImageIsAttachedAsAnImageWholeFile() {
        ContextItemData item = WebAttachmentItems.contextItem(
            new WebPromptRoutes.Attachment("a1", DIR.resolve("photo.png"), "photo.png", true), "Image");
        assertEquals(AttachmentKind.IMAGE, item.getAttachmentKind());
        assertEquals(DIR.resolve("photo.png").toString(), item.getPath());
        assertEquals("photo.png", item.getName());
        assertEquals("Image", item.getFileTypeName());
        assertFalse(item.isSelection());
    }

    @Test
    void anythingElseIsAttachedAsAFile() {
        ContextItemData item = WebAttachmentItems.contextItem(
            new WebPromptRoutes.Attachment("a2", DIR.resolve("log.txt"), "log.txt", false), "Text");
        assertEquals(AttachmentKind.BINARY, item.getAttachmentKind());
    }
}
