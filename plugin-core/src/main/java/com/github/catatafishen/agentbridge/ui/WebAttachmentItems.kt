package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.services.web.WebPromptRoutes
import com.intellij.openapi.fileTypes.FileTypeManager

/**
 * Files uploaded from the web UI as the prompt's context items, the same shape a file pasted into
 * the IDE's prompt editor gets (see [PasteAttachmentHandler]).
 */
object WebAttachmentItems {

    fun toContextItem(attachment: WebPromptRoutes.Attachment): ContextItemData =
        contextItem(attachment, FileTypeManager.getInstance().getFileTypeByFileName(attachment.name()).name)

    /** The item for [attachment]: the agent gets an image as an image and anything else as a file. */
    @JvmStatic
    fun contextItem(attachment: WebPromptRoutes.Attachment, fileTypeName: String): ContextItemData =
        ContextItemData(
            path = attachment.path().toAbsolutePath().toString(),
            name = attachment.name(),
            startLine = 1,
            endLine = 0,
            fileTypeName = fileTypeName,
            isSelection = false,
            attachmentKind = if (attachment.image()) AttachmentKind.IMAGE else AttachmentKind.BINARY,
        )
}
