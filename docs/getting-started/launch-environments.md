# Running an Agent in a VM, Container or Sandbox

By default AgentBridge starts each agent CLI (Claude Code, Codex, Copilot, …) directly on your machine. A **launch
environment** starts it somewhere else instead: in the bubblewrap sandbox, in a container, on an ssh host, or in a VM.

AgentBridge itself stays on your machine. File edits, `run_command`, run configurations, approvals and the diff review
all happen here, and the agent reaches them over MCP. Only the agent CLI and its **own** built-in tools (for example
Claude's `Bash`) run inside the environment.

## Choosing where an agent runs

1. Open **Settings | Tools | AgentBridge | Agents | <agent>**.
2. Under **Launch**, pick an entry in **Run in**:
    - **This machine**: the default.
    - **Bubblewrap sandbox** (Linux only): hides your home directory and the project files from the agent's own tools,
      so it works on the project through AgentBridge. Requires the `bubblewrap` package.
    - Any environment you defined yourself.
3. Expand **Command preview** to see exactly what will run.

Each agent has its own setting, so you can sandbox one agent and leave the others alone.

## Defining your own environment

Open **Settings | Tools | AgentBridge | Agents | Launch Environments** and click **+**. Start from a preset:

| Preset          | Use it for                                                                                  |
|-----------------|---------------------------------------------------------------------------------------------|
| Launcher script | A VM or sandbox tool driven by your own script                                             |
| Docker container| An image that has the agent CLI installed and signed in                                     |
| SSH host        | Another machine; the agent's port is forwarded back with `ssh -R`                           |

The arguments are one per line, and can use these placeholders:

| Placeholder           | Expands to                                                                                  |
|-----------------------|---------------------------------------------------------------------------------------------|
| `{agentCommand}`      | The agent and its arguments, as separate arguments. Must be on its own line                |
| `{agentShellCommand}` | The agent as one shell command (`export …; cd <project> && exec <agent> …`), for `ssh` or `sh -c` |
| `$PROJECT_DIR$`       | The project directory                                                                       |
| `{mcpPort}`           | This project's AgentBridge MCP port                                                         |
| `{mcpUrl}`            | The MCP URL the agent is given                                                              |
| `{agentId}`           | The agent id, e.g. `claude-cli`, so one script can serve several agents                    |

Exactly one argument must be `{agentCommand}` or contain `{agentShellCommand}`. The dialog shows a live preview for
any agent.

## Requirements for a custom environment

- **Same project path.** The project must be at the same absolute path inside the environment as on your machine,
  because the agent and AgentBridge exchange file paths.
- **Reach the MCP port.** AgentBridge's MCP server only listens on `127.0.0.1` of your machine. The environment must
  share the network (`docker --network host` on Linux) or forward `{mcpPort}` back to this machine (`ssh -R`, a VM
  port forward). Set **MCP host** to the address the agent should use; keep `127.0.0.1` for a forwarded port.
- **The agent is installed and signed in** inside the environment. AgentBridge looks the binary up there; a binary path
  set on the agent page is used as written.
- **Copilot and Kiro** read agent definitions that AgentBridge writes to `~/.copilot` and `~/.kiro` on your machine. The
  environment must share those directories.
- **Environment variables.** AgentBridge sets some variables for the agent (for example `OPENCODE_CONFIG_CONTENT`).
  The wrapper process receives them, but a container or VM does not see them unless they are passed on. Use
  `{agentShellCommand}` (as the Docker preset does with `sh -c`), which exports them, or forward them in your script.
- **Junie** connects to AgentBridge only over stdio, which needs your machine's Java runtime and the plugin's files, so
  it only runs directly on this machine (not in the Bubblewrap sandbox or a custom environment).

## Example: a VM such as Claude Cage

A VM is driven through the **Launcher script** preset. Your script receives the project directory, the MCP port and the
agent command, and starts the agent inside the VM:

```text
Executable: /Users/me/bin/vm-agent
Arguments:  $PROJECT_DIR$
            {mcpPort}
            {agentCommand}
MCP host:   127.0.0.1   (if the script forwards the port into the VM)
```

The script must mount the project at the same path inside the VM, forward the port, and pass stdin and stdout through
unchanged, because the agent talks to AgentBridge over them.

> The maintainers have not tested this with Claude Cage or on macOS. If you use it, please report what worked on
> [#1357](https://github.com/catatafishen/agentbridge/issues/1357).

## Known limitations

- **Claude over HTTP.** On your machine, Claude reaches AgentBridge through a small stdio bridge. In the Bubblewrap
  sandbox and in custom environments it connects over HTTP instead, because the bridge needs your machine's Java
  runtime and plugin files. If Claude reports "MCP disconnected" after a long pause, please report it.
- **Switching agents mid-conversation** copies the conversation into the new agent's session files on your machine.
  An agent in a custom environment does not see those files unless the environment shares its home directory.
- **OpenCode** in a custom environment is version-checked by running `opencode --version` through the wrapper before
  each start, which can add a few seconds if the wrapper starts a VM or container.
