package com.github.catatafishen.agentbridge.settings.launch

import com.github.catatafishen.agentbridge.launch.BwrapEnvironment
import com.github.catatafishen.agentbridge.launch.HostEnvironment
import com.github.catatafishen.agentbridge.launch.LaunchEnvironment
import com.github.catatafishen.agentbridge.launch.LaunchRequest
import com.github.catatafishen.agentbridge.launch.WrapperEnvironment
import java.io.IOException

/**
 * User-facing text about launch environments for the settings UI. Pure: the UI classes only
 * place these strings.
 */
object LaunchEnvironmentText {

    /** What choosing [environment] means for [agentName], in one or two sentences. */
    fun describe(environment: LaunchEnvironment, agentName: String): String = when (environment) {
        is HostEnvironment -> "AgentBridge starts $agentName directly on this machine."
        is BwrapEnvironment ->
            "$agentName runs in a bubblewrap sandbox on this machine. Your home directory and the " +
                "project's files are hidden from its own tools, so it works on the project through " +
                "AgentBridge. The network is not isolated. Linux only."

        is WrapperEnvironment ->
            "$agentName is started through '${environment.definition().executable.trim()}'. Its binary " +
                "is looked up inside that environment, and it reaches AgentBridge's MCP server at " +
                "${environment.mcpHost()}. The project must be at the same path there."

        else -> environment.displayName()
    }

    /** Where commands run once [environment] is chosen; answers "which machine runs what". */
    fun executionNote(environment: LaunchEnvironment, agentName: String): String =
        if (environment is HostEnvironment) {
            "AgentBridge tools and $agentName's own tools both run on this machine."
        } else {
            "AgentBridge tools (file edits, run_command, run configurations) run on this machine with " +
                "your approvals. $agentName's own built-in tools run in ${environment.displayName()}."
        }

    /**
     * The command [environment] would run for [request], formatted for the preview. Never throws:
     * a problem building the command is returned as the text to show.
     */
    fun preview(environment: LaunchEnvironment, request: LaunchRequest): String = try {
        val command = when (environment) {
            is BwrapEnvironment -> environment.preview(request)
            is WrapperEnvironment -> environment.preview(request)
            else -> environment.wrap(request)
        }.toList()
        LaunchPreviewFormatter.format(command)
    } catch (e: IOException) {
        "Cannot build the command: ${e.message}"
    }
}
