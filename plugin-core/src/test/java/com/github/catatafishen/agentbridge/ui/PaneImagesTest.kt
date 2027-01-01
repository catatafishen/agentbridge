package com.github.catatafishen.agentbridge.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.Dimension
import java.awt.image.BufferedImage
import java.util.ArrayDeque
import java.util.concurrent.Executor

class PaneImagesTest {

    private class Queue : Executor {
        private val tasks = ArrayDeque<Runnable>()
        override fun execute(task: Runnable) {
            tasks += task
        }

        fun runAll() {
            while (tasks.isNotEmpty()) tasks.poll().run()
        }
    }

    private val image = ChatImage(BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), Dimension(1, 1))
    private val background = Queue()
    private val edt = Queue()
    private val reads = mutableListOf<String>()
    private var loadedCount = 0

    private val images = PaneImages(
        read = {
            reads += it
            when (it) {
                "/image" -> image
                "/damaged" -> throw IndexOutOfBoundsException("bad chunk")
                else -> null
            }
        },
        background = background,
        edt = edt,
        onLoaded = { loadedCount++ },
    )

    @Test
    fun `an image can be shown once it is loaded, and is announced then`() {
        assertFalse(images.request("/image"))
        background.runAll()
        assertNull(images["/image"], "only the EDT may see it appear")
        assertEquals(0, loadedCount)

        edt.runAll()

        assertEquals(1, loadedCount)
        assertTrue(images.request("/image"))
        assertSame(image, images["/image"])
    }

    @Test
    fun `a file is read once, however often the message is rendered`() {
        repeat(3) { images.request("/image") }
        background.runAll()
        edt.runAll()
        images.request("/image")
        background.runAll()

        assertEquals(listOf("/image"), reads)
    }

    @Test
    fun `a file that holds no readable image is not announced and not read again`() {
        listOf("/text", "/damaged").forEach { path ->
            assertFalse(images.request(path))
            background.runAll()
            edt.runAll()
            assertFalse(images.request(path))
            background.runAll()
        }

        assertEquals(listOf("/text", "/damaged"), reads)
        assertEquals(0, loadedCount)
    }

    @Test
    fun `an image that arrives after the message is gone is dropped`() {
        images.request("/image")
        background.runAll()
        images.dispose()
        edt.runAll()

        assertEquals(0, loadedCount)
        assertNull(images["/image"])
        assertFalse(images.request("/other"))
        background.runAll()
        assertEquals(listOf("/image"), reads)
    }
}
