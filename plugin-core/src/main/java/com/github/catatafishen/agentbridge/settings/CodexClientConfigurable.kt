package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.services.AgentProfileManager
import com.github.catatafishen.agentbridge.settings.launch.AgentLaunchSection
import com.github.catatafishen.agentbridge.ui.runAuthInEmbeddedTerminal
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.ui.HyperlinkLabel
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.UIUtil
import javax.swing.JOptionPane

@Suppress("unused")
class CodexClientConfigurable(private val project: Project) :
    BoundConfigurable("Codex"),
    SearchableConfigurable {

    private val statusLabel = JBLabel(CHECKING)
    private val launchSection = AgentLaunchSection(project, PROFILE_ID, "Codex", "codex")

    override fun getId(): String = ID

    override fun createPanel() = panel {
        row("Binary:") { cell(statusLabel) }
        row {
            text(
                "Install with <code>npm install -g @openai/codex</code>, then run " +
                    "<code>codex login</code>. Authentication problems are reported by Codex " +
                    "itself when you send a prompt.",
                MAX_LINE_LENGTH_WORD_WRAP
            ).applyToComponent { foreground = UIUtil.getContextHelpForeground() }
        }
        row {
            val link = HyperlinkLabel("Install Codex CLI — npmjs.com/@openai/codex")
            link.setHyperlinkTarget("https://www.npmjs.com/package/@openai/codex")
            cell(link)
        }
        separator()
        launchSection.binaryPathRow(this, "Codex binary path:")
        AgentAppearanceRows.bubbleColorRow(
            this,
            PROFILE_ID,
            "Choose a theme-aware accent color for message bubbles when using Codex."
        )
        separator()
        // Button labels include literal CLI commands ("codex login") which must stay lowercase.
        @Suppress("DialogTitleCapitalization")
        row { button("Sign in (codex login)") { openSignInTerminal(false) } }
        @Suppress("DialogTitleCapitalization")
        row { button("Sign in — headless (codex login --device-auth)") { openSignInTerminal(true) } }
        row {
            text(
                "Use <i>headless</i> sign-in on remote/SSH machines where a browser cannot " +
                    "open automatically.",
                MAX_LINE_LENGTH_WORD_WRAP
            ).applyToComponent { foreground = UIUtil.getContextHelpForeground() }
        }
        launchSection.render(this@panel)
    }

    override fun reset() {
        super<BoundConfigurable>.reset()
        refreshStatusAsync()
        launchSection.reset()
    }

    private fun refreshStatusAsync() {
        statusLabel.text = CHECKING
        statusLabel.foreground = UIUtil.getLabelForeground()
        ApplicationManager.getApplication().executeOnPooledThread {
            val version = AcpClientBinaryResolver(PROFILE_ID, "codex").detectVersion()
            ApplicationManager.getApplication().invokeLater {
                if (version != null) {
                    statusLabel.text = "✓ Codex CLI found — $version"
                    statusLabel.foreground = JBColor(0x008000, 0x4EC94E)
                } else {
                    statusLabel.text =
                        "Codex CLI not found on PATH — install with npm install -g @openai/codex"
                    statusLabel.foreground = JBColor.RED
                }
            }
        }
    }

    private fun openSignInTerminal(deviceAuth: Boolean) {
        val customPath = AgentProfileManager.getInstance().loadBinaryPath(PROFILE_ID)
        val binary = if (!customPath.isNullOrEmpty()) customPath else "codex"
        val cmd = if (deviceAuth) "$binary login --device-auth" else "$binary login"
        runAuthInEmbeddedTerminal(project, cmd, "Codex Sign In") {
            openExternalTerminal(cmd)
        }
    }

    private fun openExternalTerminal(cmd: String) {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val os = System.getProperty("os.name", "").lowercase()
                when {
                    os.contains("win") ->
                        ProcessBuilder("cmd", "/c", "start", "cmd", "/k", cmd).start()

                    os.contains("mac") ->
                        ProcessBuilder(
                            "osascript", "-e",
                            "tell application \"Terminal\" to do script \"$cmd\""
                        ).start()

                    else -> ProcessBuilder(
                        "sh", "-c",
                        "x-terminal-emulator -e '$cmd' || gnome-terminal -- bash -c '$cmd' " +
                            "|| xterm -e bash -c '$cmd'"
                    ).start()
                }
            } catch (ex: Exception) {
                ApplicationManager.getApplication().invokeLater {
                    JOptionPane.showMessageDialog(
                        null,
                        "Could not open a terminal. Run manually: $cmd",
                        "Codex Sign In",
                        JOptionPane.INFORMATION_MESSAGE
                    )
                }
            }
        }
    }

    companion object {
        const val ID = "com.github.catatafishen.agentbridge.client.codex"
    }
}

private const val CHECKING = "Checking…"

// Mirrors CodexClient.PROFILE_ID (kept in sync; cannot reference the Java constant from a const val).
private const val PROFILE_ID = "codex"
