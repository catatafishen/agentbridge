package com.github.catatafishen.agentbridge.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Color
import java.awt.Dimension
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import javax.imageio.ImageIO

class ChatImageTest {

    @TempDir
    lateinit var dir: File

    private fun imageFile(width: Int, height: Int, format: String = "png"): File {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply { color = Color.RED; fillRect(0, 0, width, height) }.dispose()
        return File(dir, "image.$format").also { assertTrue(ImageIO.write(image, format, it)) }
    }

    @Test
    fun `a small image is kept as it is`() {
        val image = ChatImage.read(imageFile(30, 20))

        assertNotNull(image)
        assertEquals(Dimension(30, 20), image!!.fileSize)
        assertEquals(Dimension(30, 20), Dimension(image.pixels.width, image.pixels.height))
        assertEquals(Color.RED.rgb, image.pixels.getRGB(15, 10))
    }

    @Test
    fun `a large image is reduced, but its own size is remembered`() {
        listOf(3200 to 1600, 9000 to 4500).forEach { (width, height) ->
            val image = ChatImage.read(imageFile(width, height))!!

            assertEquals(Dimension(width, height), image.fileSize)
            assertEquals(Dimension(1600, 800), Dimension(image.pixels.width, image.pixels.height))
            assertEquals(Color.RED.rgb, image.pixels.getRGB(800, 400))
        }
    }

    @Test
    fun `a very narrow image can be read`() {
        val image = ChatImage.read(imageFile(1, 5000))!!

        assertEquals(Dimension(1, 800), Dimension(image.pixels.width, image.pixels.height))
    }

    @Test
    fun `the format is taken from the content, not from the file name`() {
        val misnamed = File(dir, "photo.txt")
        imageFile(8, 8, "jpg").copyTo(misnamed)

        assertNotNull(ChatImage.read(misnamed))
    }

    @Test
    fun `a file that is no image, a directory and a missing file hold no image`() {
        val text = File(dir, "notes.png").apply { writeText("not an image") }

        assertNull(ChatImage.read(text))
        assertNull(ChatImage.read(dir))
        assertNull(ChatImage.read(File(dir, "missing.png")))
    }

    @Test
    fun `a damaged image is an error`() {
        val file = imageFile(200, 200)
        file.writeBytes(file.readBytes().copyOf(60))

        assertThrows(IOException::class.java) { ChatImage.read(file) }
    }

    @Test
    fun `a size is reduced in proportion, never enlarged and never empty`() {
        assertEquals(Dimension(100, 50), ChatImage.fitInside(Dimension(100, 50), 400, 400))
        assertEquals(Dimension(200, 100), ChatImage.fitInside(Dimension(1000, 500), 200, 400))
        assertEquals(Dimension(100, 400), ChatImage.fitInside(Dimension(500, 2000), 200, 400))
        assertEquals(Dimension(1, 400), ChatImage.fitInside(Dimension(1, 4000), 200, 400))
    }
}
