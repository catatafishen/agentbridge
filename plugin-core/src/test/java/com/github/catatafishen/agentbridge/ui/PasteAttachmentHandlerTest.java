package com.github.catatafishen.agentbridge.ui;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure-logic tests for {@link PasteAttachmentHandler}'s static helpers. No IDE / Project
 * fixture is required — these cover the encoding and conversion that runs on the pool thread
 * when a paste is intercepted. Naming the saved file is covered by {@code PastedFilesTest}.
 */
class PasteAttachmentHandlerTest {

    @Test
    void encodeAsPng_roundTripsThroughImageIO() throws Exception {
        BufferedImage original = new BufferedImage(8, 4, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = original.createGraphics();
        try {
            g.setColor(Color.RED);
            g.fillRect(0, 0, 8, 4);
        } finally {
            g.dispose();
        }

        byte[] bytes = PasteAttachmentHandler.Companion.encodeAsPng(original);

        assertNotNull(bytes);
        assertTrue(bytes.length > 8, "PNG payload should be non-trivial");
        // PNG magic header
        assertEquals((byte) 0x89, bytes[0]);
        assertEquals((byte) 0x50, bytes[1]); // 'P'
        assertEquals((byte) 0x4E, bytes[2]); // 'N'
        assertEquals((byte) 0x47, bytes[3]); // 'G'

        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(bytes));
        assertNotNull(decoded, "PNG bytes must decode back via ImageIO");
        assertEquals(8, decoded.getWidth());
        assertEquals(4, decoded.getHeight());
    }

    @Test
    void toBufferedImage_returnsSameInstanceWhenAlreadyBuffered() {
        BufferedImage original = new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB);
        BufferedImage result = PasteAttachmentHandler.Companion.toBufferedImage(original);
        assertSame(original, result);
    }

    @Test
    void toBufferedImage_convertsArbitraryImage() {
        Image volatileImage = new BufferedImage(5, 7, BufferedImage.TYPE_INT_RGB)
            .getScaledInstance(5, 7, Image.SCALE_FAST);
        BufferedImage result = PasteAttachmentHandler.Companion.toBufferedImage(volatileImage);
        assertEquals(5, result.getWidth());
        assertEquals(7, result.getHeight());
    }
}
