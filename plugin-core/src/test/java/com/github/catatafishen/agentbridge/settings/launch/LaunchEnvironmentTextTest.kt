package com.github.catatafishen.agentbridge.settings.launch

import com.github.catatafishen.agentbridge.launch.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LaunchEnvironmentTextTest {

    private val request =
        LaunchRequest(listOf("claude", "--verbose"), "claude-cli", "/work/proj", listOf(), mapOf(), 8642)

    private fun cage(vararg args: String) =
        WrapperEnvironment(WrapperDefinition.create("Cage", " /opt/cage/launch ", args.toList(), "10.0.2.2"))

    @Test
    fun `host description says the agent starts on this machine`() {
        assertEquals(
            "AgentBridge starts Claude directly on this machine.",
            LaunchEnvironmentText.describe(HostEnvironment.INSTANCE, "Claude"),
        )
    }

    @Test
    fun `wrapper description names the trimmed executable and the MCP host the guest uses`() {
        val text = LaunchEnvironmentText.describe(cage("{agentCommand}"), "Claude")

        assertTrue(text.contains("started through '/opt/cage/launch'"), text)
        assertTrue(text.contains("MCP server at 10.0.2.2"), text)
        assertTrue(text.contains("same path"), text)
    }

    @Test
    fun `bwrap description warns that it is Linux only`() {
        assertTrue(LaunchEnvironmentText.describe(BwrapEnvironment.INSTANCE, "Codex").endsWith("Linux only."))
    }

    @Test
    fun `on this machine both kinds of tools run locally`() {
        assertEquals(
            "AgentBridge tools and Claude's own tools both run on this machine.",
            LaunchEnvironmentText.executionNote(HostEnvironment.INSTANCE, "Claude"),
        )
    }

    @Test
    fun `elsewhere AgentBridge tools stay on this machine and built-in tools run in the environment`() {
        val note = LaunchEnvironmentText.executionNote(cage("{agentCommand}"), "Claude")

        assertTrue(note.contains("run on this machine with your approvals"), note)
        assertTrue(note.endsWith("Claude's own built-in tools run in Cage."), note)
    }

    @Test
    fun `host preview is the agent command itself`() {
        assertEquals("claude\n  --verbose", LaunchEnvironmentText.preview(HostEnvironment.INSTANCE, request))
    }

    @Test
    fun `wrapper preview expands placeholders without needing the executable to exist`() {
        assertEquals(
            "/opt/cage/launch\n  --port=8642\n  claude\n  --verbose",
            LaunchEnvironmentText.preview(cage("--port={mcpPort}", "{agentCommand}"), request),
        )
    }

    @Test
    fun `an invalid wrapper is shown as the reason instead of throwing`() {
        val text = LaunchEnvironmentText.preview(cage("no-slot"), request)

        assertTrue(text.startsWith("Cannot build the command: Launch environment 'Cage' is not valid"), text)
    }
}
