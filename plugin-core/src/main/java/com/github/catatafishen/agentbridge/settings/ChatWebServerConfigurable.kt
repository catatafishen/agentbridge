package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.services.ChatWebServer
import com.github.catatafishen.agentbridge.services.web.WebPairingCodes
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindIntValue
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.panel
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import javax.swing.JButton
import javax.swing.JOptionPane
import javax.swing.Timer

class ChatWebServerConfigurable(private val project: Project) :
    BoundConfigurable("Web Access"),
    SearchableConfigurable {

    override fun getId(): String = "com.github.catatafishen.agentbridge.web-access"

    private val settings get() = ChatWebServerSettings.getInstance(project)
    private val urlLabel = JBLabel("").apply { cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) }
    private val appQrPanel = QrCodePanel()
    private val certQrPanel = QrCodePanel()
    private val certQrRow = buildQrColumn(certQrPanel, "Install CA cert")
    private val appQrRow = buildQrColumn(appQrPanel, "Pair a device")
    /** Selectable, so the code can also be copied by hand. */
    private val pairingCodeLabel = JBLabel(NO_CODE).apply { setCopyable(true) }
    private val copyCodeButton = JButton("Copy").also { btn ->
        btn.addActionListener {
            val code = pairingCodeLabel.text
            if (code != NO_CODE) copyToClipboard(code, btn)
        }
    }
    private val devicesLabel = JBLabel("…")
    private var removeConsumedListener: Runnable? = null
    private var expiryTimer: Timer? = null
    private var startStopButton: JButton? = null
    private val copyUrlButton = JButton("Copy URL").also { btn ->
        btn.addActionListener {
            val url = getServerUrl()
            if (url.isNotEmpty()) copyToClipboard(url, btn)
        }
    }

    override fun createPanel() = panel {
        row {
            comment(
                "Serve the chat panel as a local web app for devices on the same network (phone, tablet, etc.) " +
                    "that you have paired below. Supports prompt sending, nudging, quick replies, and PWA push " +
                    "notifications."
            )
        }
        separator()
        row {
            checkBox("Start web server automatically when project opens")
                .bindSelected({ settings.isEnabled }, { settings.isEnabled = it })
        }
        row("Port:") {
            spinner(1024..65535, 1)
                .bindIntValue({ settings.port }, { settings.port = it })
        }
        row {
            checkBox("Static port (fail if busy instead of auto-allocating)")
                .comment(
                    "When enabled, the server will not try alternative ports if the configured " +
                        "port is already in use — it will fail with an error instead."
                )
                .bindSelected({ settings.isStaticPort }, { settings.isStaticPort = it })
        }
        row {
            checkBox("Use HTTPS (generates self-signed CA cert for device trust)")
                .bindSelected({ settings.isHttpsEnabled }, { settings.isHttpsEnabled = it })
        }
        separator()
        row {
            startStopButton = button(getStartStopLabel()) { toggleServer() }.component
        }
        row("URL:") {
            cell(urlLabel).align(AlignX.FILL)
            cell(copyUrlButton)
        }
        row("Pairing code:") {
            cell(pairingCodeLabel)
            cell(copyCodeButton)
            button("New Code") { issuePairingCode() }
        }.rowComment(
            "A device must be paired before it can use the web UI. Scan the first QR code with the device " +
                "to pair it, or open the URL there and type the code. A code works once and expires after " +
                "${WebPairingCodes.TTL.toMinutes()} minutes; a new code and QR code appear here as soon as " +
                "it is used or expires."
        )
        row {
            cell(appQrRow)
            cell(certQrRow)
        }
        row("Paired devices:") {
            cell(devicesLabel)
            button("Revoke All") { revokeAllDevices() }
        }
        onReset { updateUrlAndQr(); refreshDevices(); startStopButton?.text = getStartStopLabel() }
        watchPairingCode()
    }

    /**
     * Shows a new code and QR as soon as the current one is used or expires, so the QR on screen
     * always pairs. A device paired by it also shows up in the device list at once.
     */
    private fun watchPairingCode() {
        stopWatchingPairingCode()
        val codes = ChatWebServer.getInstance(project).webAuth.codes()
        // The settings dialog is modal: an update queued without ModalityState.any() would wait for it to close.
        removeConsumedListener = codes.onConsumed {
            ApplicationManager.getApplication().invokeLater({ updateUrlAndQr(); refreshDevices() }, ModalityState.any())
        }
        // Expiry is not announced, so look once a second; this is cheap and runs only while the page is open.
        expiryTimer = Timer(EXPIRY_CHECK_MS) {
            if (ChatWebServer.getInstance(project).isRunning && (codes.current() == null)) updateUrlAndQr()
        }.apply { start() }
    }

    private fun stopWatchingPairingCode() {
        removeConsumedListener?.run()
        removeConsumedListener = null
        expiryTimer?.stop()
        expiryTimer = null
    }

    override fun disposeUIResources() {
        stopWatchingPairingCode()
        super<BoundConfigurable>.disposeUIResources()
    }

    private fun issuePairingCode() {
        ChatWebServer.getInstance(project).webAuth.codes().issue()
        updateUrlAndQr()
    }

    /** The credential store may block on the OS keychain, so the device list is read off the UI thread. */
    private fun refreshDevices() {
        val sessions = ChatWebServer.getInstance(project).webAuth.sessions()
        ApplicationManager.getApplication().executeOnPooledThread {
            val labels = sessions.list().map { it.label() }
            ApplicationManager.getApplication().invokeLater({
                devicesLabel.text = if (labels.isEmpty()) "None" else "${labels.size}: ${labels.joinToString(", ")}"
            }, ModalityState.any())
        }
    }

    private fun revokeAllDevices() {
        val sessions = ChatWebServer.getInstance(project).webAuth.sessions()
        ApplicationManager.getApplication().executeOnPooledThread {
            sessions.revokeAll()
            refreshDevices()
        }
    }

    private fun buildQrColumn(qr: QrCodePanel, label: String): JBPanel<*> {
        val col = JBPanel<JBPanel<*>>(BorderLayout())
        val header = JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.LEFT, 0, 0))
        header.add(JBLabel(label))
        col.add(header, BorderLayout.NORTH)
        col.add(qr, BorderLayout.CENTER)
        return col
    }

    private fun toggleServer() {
        val ws = ChatWebServer.getInstance(project)
        if (ws.isRunning) {
            ws.stop(); refresh()
        } else {
            apply()
            startStopButton?.let { it.isEnabled = false; it.text = "Starting…" }
            Thread({
                try {
                    ws.start()
                } catch (e: Exception) {
                    ApplicationManager.getApplication().invokeLater {
                        JOptionPane.showMessageDialog(
                            null,
                            "Failed to start web server: ${e.message}",
                            "Chat Web Server Error", JOptionPane.ERROR_MESSAGE
                        )
                        refresh()
                    }
                    return@Thread
                }
                ApplicationManager.getApplication().invokeLater(::refresh)
            }, "ChatWebServer-start").start()
        }
    }

    private fun refresh() {
        startStopButton?.let { it.isEnabled = true; it.text = getStartStopLabel() }
        updateUrlAndQr()
    }

    private fun getStartStopLabel(): String {
        val ws = ChatWebServer.getInstance(project)
        return if (ws.isRunning) "Stop Web Server" else "Start Web Server"
    }

    private fun updateUrlAndQr() {
        val ws = ChatWebServer.getInstance(project)
        val url = getServerUrl()
        if (url.isEmpty()) {
            urlLabel.text = "<html><i style='color:gray'>Not running</i></html>"
            pairingCodeLabel.text = NO_CODE
            copyCodeButton.isEnabled = false
            appQrPanel.setUrl(null); certQrPanel.setUrl(null)
        } else {
            urlLabel.text = "<html><a href='$url'>$url</a></html>"
            val codes = ws.webAuth.codes()
            val code = codes.current() ?: codes.issue()
            pairingCodeLabel.text = WebPairingCodes.format(code)
            copyCodeButton.isEnabled = true
            appQrPanel.setUrl(WebPairingCodes.pairingUrl(url, code))
            if (isRunningHttps()) {
                val host = ChatWebServer.getLanIp() ?: "localhost"
                certQrPanel.setUrl("http://$host:${ws.httpCertPort}/cert.crt")
            } else {
                certQrPanel.setUrl(null)
            }
        }
        certQrRow.isVisible = isRunningHttps()
    }

    private fun getServerUrl(): String {
        val ws = ChatWebServer.getInstance(project)
        if (!ws.isRunning) return ""
        val protocol = if (ws.isHttps) "https" else "http"
        val host = ChatWebServer.getLanIp() ?: "localhost"
        return "$protocol://$host:${ws.port}"
    }

    private fun isRunningHttps(): Boolean {
        val ws = ChatWebServer.getInstance(project)
        return ws.isRunning && ws.isHttps
    }

    private fun copyToClipboard(text: String, feedbackButton: JButton) {
        CopyPasteManager.getInstance().setContents(StringSelection(text))
        val orig = feedbackButton.text
        feedbackButton.text = "Copied!"
        Timer(2000) { feedbackButton.text = orig }.apply { isRepeats = false }.start()
    }

    private companion object {
        /** Shown in place of the code while the server is not running. */
        const val NO_CODE = "–"
        const val EXPIRY_CHECK_MS = 1000
    }
}
