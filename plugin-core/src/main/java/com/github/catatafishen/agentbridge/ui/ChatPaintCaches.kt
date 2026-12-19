package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.ui.ChatPaintCaches.LIMIT_BYTES
import java.awt.image.BufferedImage
import java.awt.image.DataBuffer

/** Something that keeps pre-rendered images for painting and can drop them on request. */
internal fun interface PaintCacheOwner {
    /** Drops the cached images. The next paint re-renders them. */
    fun dropPaintCache()
}

/**
 * Caps the memory held by the chat's pre-rendered paint caches (tool chips, bubble backgrounds and
 * Markdown frames).
 *
 * Every chat component used to keep its last rendered image for as long as the component lived. A
 * long conversation keeps thousands of rows alive, and an IDE ran out of its 4 GB heap with 1.8 GB
 * in these images. Owners now report their images here on each paint; once the total exceeds
 * [LIMIT_BYTES], the least recently painted owners drop theirs. Rows scrolled out of view are the
 * ones evicted, and they re-render when they are painted again.
 *
 * Confined to the EDT, where all painting happens.
 */
internal object ChatPaintCaches {

    /** Several screens' worth of HiDPI chat content, so visible rows are never evicted. */
    private const val LIMIT_BYTES = 128L shl 20

    private val budget = LruByteBudget<PaintCacheOwner>(LIMIT_BYTES) { it.dropPaintCache() }

    /** Reports that [owner] now holds [images] (nulls ignored) and marks it as recently painted. */
    fun track(owner: PaintCacheOwner, vararg images: BufferedImage?) {
        budget.record(owner, images.sumOf { it?.let(::imageBytes) ?: 0L })
    }

    /** Forgets [owner], which has dropped its images itself (for example when it left the UI). */
    fun release(owner: PaintCacheOwner) {
        budget.release(owner)
    }

    internal fun imageBytes(image: BufferedImage): Long {
        val buffer = image.raster.dataBuffer
        val bits = buffer.size.toLong() * buffer.numBanks * DataBuffer.getDataTypeSize(buffer.dataType)
        return bits / Byte.SIZE_BITS
    }
}
