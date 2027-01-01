package com.github.catatafishen.agentbridge.ui

import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.concurrency.AppExecutorUtil
import java.io.File
import java.util.concurrent.Executor
import javax.swing.SwingUtilities

/**
 * The images of one chat message. Each file is read once, in the background: a streaming message is re-rendered many
 * times a second, and a message keeps showing what the file held when it was first shown, even if the agent later
 * writes its next screenshot to the same path.
 *
 * Confined to the EDT, apart from [read].
 *
 * @param read     reads the image file at a path; null when it holds no image
 * @param onLoaded called on the EDT when another image can be shown
 */
internal class PaneImages(
    private val read: (String) -> ChatImage? = { ChatImage.read(File(it)) },
    private val background: Executor = AppExecutorUtil.getAppExecutorService(),
    private val edt: Executor = Executor { SwingUtilities.invokeLater(it) },
    private val onLoaded: () -> Unit,
) {
    private val loaded = HashMap<String, ChatImage>()
    private val requested = HashSet<String>()
    private var disposed = false

    /** The image at [path], or null when it is not loaded. */
    operator fun get(path: String): ChatImage? = loaded[path]

    /** Whether the image at [path] can be shown now. The first time it is asked for, this starts loading it. */
    fun request(path: String): Boolean {
        if (path in loaded) return true
        if (!disposed && requested.add(path)) background.execute { load(path) }
        return false
    }

    fun dispose() {
        disposed = true
        loaded.clear()
    }

    private fun load(path: String) {
        val image = try {
            read(path)
        } catch (e: Exception) {
            // Not only IOException: the decoders throw various runtime exceptions for damaged files.
            LOG.warn("Cannot show the image $path in the chat; the message links to it instead", e)
            null
        } ?: return
        edt.execute {
            if (!disposed) {
                loaded[path] = image
                onLoaded()
            }
        }
    }

    private companion object {
        private val LOG = Logger.getInstance(PaneImages::class.java)
    }
}
