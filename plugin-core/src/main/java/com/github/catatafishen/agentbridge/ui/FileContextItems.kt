package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.psi.PlatformApiCompat
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.VirtualFile

/**
 * A whole project file as a prompt's context item, as the editor's "Add File" action and a file
 * referenced from the web UI both attach it.
 */
object FileContextItems {

    fun wholeFile(file: VirtualFile): ContextItemData {
        val lineCount = PlatformApiCompat.readActionCompute {
            FileDocumentManager.getInstance().getDocument(file)?.lineCount ?: 0
        }
        return ContextItemData(
            path = file.path,
            name = file.name,
            startLine = 1,
            endLine = lineCount,
            fileTypeName = file.fileType.name,
            isSelection = false,
            attachmentKind = AttachmentKind.forFile(file),
        )
    }
}
