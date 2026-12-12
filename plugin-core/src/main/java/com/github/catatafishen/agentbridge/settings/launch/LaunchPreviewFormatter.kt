package com.github.catatafishen.agentbridge.settings.launch

/**
 * Formats a launch command for the read-only preview on agent pages and in the wrapper dialog:
 * one argument per line, with bwrap's multi-argument flags (e.g. `--bind src dest`) kept on one
 * line so the sandbox mounts stay readable.
 */
object LaunchPreviewFormatter {

    /** Placeholder for the arguments AgentBridge adds itself, which depend on the session. */
    const val MANAGED_ARGUMENTS = "…"

    /** bwrap flags that take two positional arguments (src + dest). */
    private val FLAGS_WITH_TWO_ARGS = setOf(
        "--bind", "--bind-try",
        "--ro-bind", "--ro-bind-try",
        "--dev-bind", "--dev-bind-try",
        "--setenv",
    )

    /** bwrap flags that take a single positional argument. */
    private val FLAGS_WITH_ONE_ARG = setOf(
        "--tmpfs", "--proc", "--dev", "--chdir",
        "--unsetenv", "--clearenv-keep", "--size",
    )

    fun format(command: List<String>): String {
        if (command.isEmpty()) return ""
        val builder = StringBuilder(command.first()).append('\n')
        var i = 1
        while (i < command.size) {
            val arg = command[i]
            val arity = when (arg) {
                in FLAGS_WITH_TWO_ARGS -> 2
                in FLAGS_WITH_ONE_ARG -> 1
                else -> 0
            }
            val end = if (i + arity < command.size) i + arity else i
            builder.append("  ").append(command.subList(i, end + 1).joinToString(" ")).append('\n')
            i = end + 1
        }
        return builder.toString().trimEnd()
    }
}
