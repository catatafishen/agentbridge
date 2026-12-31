package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.services.RunningToolCall
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Timer

/**
 * Cancels a running tool call. The field holds exactly what the agent will get as the error, so the user
 * can add a reason before cancelling.
 */
internal class CancelCallPanel(
    private val call: RunningToolCall,
    private val onCancelled: () -> Unit,
) : JPanel(BorderLayout(JBUI.scale(6), 0)) {

    private var defaultMessage = call.defaultCancelMessage()
    private val messageField = JBTextField(defaultMessage).apply {
        toolTipText = "Sent to the agent as the error of this call. Edit it to explain why you cancelled."
        accessibleContext.accessibleName = "Message to the agent"
        addActionListener { cancel() }
    }

    /** Keeps the elapsed time current until the user edits the message. */
    private val clock = Timer(1000) { refreshDefaultMessage() }

    init {
        isOpaque = false
        alignmentX = JComponent.LEFT_ALIGNMENT
        add(messageField, BorderLayout.CENTER)
        add(JButton("Cancel Call").apply {
            isOpaque = false
            addActionListener { cancel() }
        }, BorderLayout.EAST)
    }

    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)

    override fun addNotify() {
        super.addNotify()
        clock.start()
    }

    override fun removeNotify() {
        clock.stop()
        super.removeNotify()
    }

    private fun refreshDefaultMessage() {
        if (messageField.text != defaultMessage) {
            clock.stop()
            return
        }
        defaultMessage = call.defaultCancelMessage()
        val caret = messageField.caretPosition
        messageField.text = defaultMessage
        messageField.caretPosition = minOf(caret, defaultMessage.length)
    }

    private fun cancel() {
        clock.stop()
        val message = messageField.text
        showNote("Cancelling...")
        val app = ApplicationManager.getApplication()
        // Off the EDT: see RunningToolCall.cancelByUser.
        app.executeOnPooledThread {
            val cancelled = call.cancelByUser(message)
            app.invokeLater(
                { if (cancelled) onCancelled() else showNote("The call had already finished.") },
                ModalityState.any(),
            )
        }
    }

    private fun showNote(text: String) {
        removeAll()
        add(JBLabel(text).apply { foreground = UIUtil.getContextHelpForeground() }, BorderLayout.WEST)
        revalidate()
        repaint()
    }
}
