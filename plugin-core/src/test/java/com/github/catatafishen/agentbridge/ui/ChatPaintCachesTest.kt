package com.github.catatafishen.agentbridge.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage

class ChatPaintCachesTest {

    @Test
    fun `an int-packed image costs four bytes per pixel`() {
        val image = BufferedImage(100, 50, BufferedImage.TYPE_INT_ARGB)
        assertEquals(100L * 50 * 4, ChatPaintCaches.imageBytes(image))
    }

    @Test
    fun `a byte-per-pixel image costs one byte per pixel`() {
        val image = BufferedImage(100, 50, BufferedImage.TYPE_BYTE_GRAY)
        assertEquals(100L * 50, ChatPaintCaches.imageBytes(image))
    }
}
