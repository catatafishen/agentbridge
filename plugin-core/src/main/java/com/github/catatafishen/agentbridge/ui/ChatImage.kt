package com.github.catatafishen.agentbridge.ui

import com.intellij.util.ui.ImageUtil
import java.awt.Dimension
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import javax.imageio.stream.ImageInputStream

/**
 * An image file shown in a chat message.
 *
 * @property pixels   the image, reduced to at most [MAX_PIXELS_WIDE] × [MAX_PIXELS_HIGH]: a bubble never shows it
 *                    larger, and a message with many full-resolution screenshots would hold hundreds of megabytes
 * @property fileSize the size of the image in the file
 */
internal class ChatImage(val pixels: BufferedImage, val fileSize: Dimension) {

    companion object {
        /** Twice what a bubble shows at most, so the image stays sharp on a high-density screen. */
        const val MAX_PIXELS_WIDE = 1600
        const val MAX_PIXELS_HIGH = 800

        /**
         * Reads an image file. Blocking; not for the EDT.
         *
         * @return null when [file] is not a regular file holding an image in a format this IDE can decode
         * @throws IOException when it is such an image, but cannot be read or is damaged
         */
        @Throws(IOException::class)
        fun read(file: File): ChatImage? {
            // Also keeps a pipe or device from blocking the thread forever.
            if (!file.isFile) return null
            return ImageIO.createImageInputStream(file)?.use { input ->
                val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
                try {
                    decode(reader, input)
                } finally {
                    reader.dispose()
                }
            }
        }

        private fun decode(reader: ImageReader, input: ImageInputStream): ChatImage {
            reader.input = input
            val fileSize = Dimension(reader.getWidth(0), reader.getHeight(0))
            val target = fitInside(fileSize, MAX_PIXELS_WIDE, MAX_PIXELS_HIGH)
            // Skips pixels while decoding, so the memory needed does not depend on the size of the image. What is
            // left is still at least twice the target size, for the smooth scaling below.
            val step = (fileSize.width / (2 * target.width)).coerceAtLeast(1)
            val param = reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) }
            val decoded = reader.read(0, param)
            val pixels = if (decoded.width <= target.width && decoded.height <= target.height) decoded
            else ImageUtil.toBufferedImage(ImageUtil.scaleImage(decoded, target.width, target.height))
            return ChatImage(pixels, fileSize)
        }

        /** [size], reduced to fit into [maxWidth] × [maxHeight] with its proportions kept. Never enlarged, never empty. */
        fun fitInside(size: Dimension, maxWidth: Int, maxHeight: Int): Dimension {
            val scale = minOf(1.0, maxWidth.toDouble() / size.width, maxHeight.toDouble() / size.height)
            return Dimension(
                (size.width * scale).toInt().coerceAtLeast(1),
                (size.height * scale).toInt().coerceAtLeast(1)
            )
        }
    }
}
