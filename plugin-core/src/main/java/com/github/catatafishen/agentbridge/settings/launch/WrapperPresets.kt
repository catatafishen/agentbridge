package com.github.catatafishen.agentbridge.settings.launch

import com.github.catatafishen.agentbridge.launch.LaunchEnvironment
import com.github.catatafishen.agentbridge.launch.WrapperCommandBuilder.AGENT_COMMAND
import com.github.catatafishen.agentbridge.launch.WrapperCommandBuilder.AGENT_SHELL_COMMAND
import com.github.catatafishen.agentbridge.launch.WrapperCommandBuilder.MCP_PORT
import com.github.catatafishen.agentbridge.launch.WrapperCommandBuilder.PROJECT_DIR

/**
 * Starting points for a new launch environment. Each fills the dialog's fields; the user then
 * replaces the parts marked in the hint. Nothing here is specific to one VM product: a VM such as
 * Claude Cage is driven through the launcher-script preset.
 */
object WrapperPresets {

    data class Preset(
        val label: String,
        val hint: String,
        val name: String,
        val executable: String,
        val args: List<String>,
        val mcpHost: String = LaunchEnvironment.LOOPBACK_HOST,
    )

    val LAUNCHER_SCRIPT = Preset(
        label = "Launcher script (VM, sandbox tool)",
        hint = "Your script starts the agent somewhere else, for example inside a VM. It must make the project " +
            "available at the same path, let the agent reach this machine's port $MCP_PORT, and pass on the " +
            "environment variables it receives (or use $AGENT_SHELL_COMMAND, which exports them).",
        name = "My VM",
        executable = "/path/to/launcher",
        args = listOf(PROJECT_DIR, MCP_PORT, AGENT_COMMAND),
    )

    val DOCKER = Preset(
        label = "Docker container",
        hint = "Replace the image with one that has the agent CLI installed and signed in. On Linux, " +
            "--network host lets the agent reach AgentBridge on 127.0.0.1. The agent is started through sh, " +
            "which sets the variables AgentBridge gives it inside the container.",
        name = "Docker",
        executable = "docker",
        args = listOf(
            "run", "-i", "--rm", "--network", "host",
            "-v", "$PROJECT_DIR:$PROJECT_DIR",
            "your-image-with-the-agent", "sh", "-c", AGENT_SHELL_COMMAND,
        ),
    )

    val SSH = Preset(
        label = "SSH host",
        hint = "Replace user@host. The remote machine needs the project at the same path; -R forwards " +
            "AgentBridge's port so the agent reaches it on the remote 127.0.0.1.",
        name = "SSH",
        executable = "ssh",
        args = listOf("-T", "-o", "ExitOnForwardFailure=yes", "-R", "$MCP_PORT:127.0.0.1:$MCP_PORT",
            "user@host", AGENT_SHELL_COMMAND),
    )

    val ALL = listOf(LAUNCHER_SCRIPT, DOCKER, SSH)
}
