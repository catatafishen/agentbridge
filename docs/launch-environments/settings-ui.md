# Settings UI

## Problem today

- Each agent page ends with a "Sandbox (Experimental)" group: a bwrap status line, a checkbox and a command preview.
  It only works on Linux. Its help text says the project is mounted, which is wrong (the code hides it).
- Adding a second launch mechanism as another group or checkbox would leave the user to work out which one takes
  precedence.

## Principles

1. **Define once, pick per agent.** Wrapper details live on one shared page. Agent pages have a single selector.
2. **One choice, no combinations.** Each agent runs in exactly one environment. Nothing can be stacked.
3. **Always show what will run.** The resolved-command preview stays on the agent page and is driven by the same pure
   `LaunchEnvironment.wrap()` used at launch.
4. **Explain why something is unavailable.** Unavailable or incompatible environments stay in the list, disabled, with
   a reason. They are not hidden.

## Settings tree

```text
AgentBridge
└── Agents
    ├── Launch Environments      <- new
    ├── GitHub Copilot
    ├── Claude CLI
    └── …
```

## Agent page: "Launch" group (replaces "Sandbox (Experimental)")

```text
┌ Launch ───────────────────────────────────────────────────────────────┐
│ Run in:   [ Host (this machine)                 ▾ ]   Manage…          │
│           ├ Host (this machine)                                        │
│           ├ Bubblewrap sandbox        (Linux only)                     │
│           ├ Docker: node-20                                            │
│           └ Cage VM                                                    │
│                                                                        │
│ ⚠ Copilot writes ~/.copilot/agents on the host; make sure the guest    │
│   home contains them.                       (only when relevant)       │
│                                                                        │
│ Exact command:                                                         │
│   /Users/me/bin/cage-agent /Users/me/proj 8642 claude --verbose …      │
│                                                                        │
│ AgentBridge tools run on this machine with your approvals. The         │
│ agent's own tools (e.g. Bash) run inside the selected environment.     │
└────────────────────────────────────────────────────────────────────────┘
```

- **Manage…** opens *Launch Environments*.
- Changing the selection offers to restart running sessions, using the existing `offerSessionRestart`.
- The binary-path field label changes to "Binary path (inside <env>)" for wrapper environments. Its status text says
  that it is checked at launch, not on the host.
- The static note at the bottom answers the issue's question about where commands run.
- Koog does not have this group.

## Launch Environments page

This follows the Custom MCP Servers page: a table with add, edit and remove actions.

| Column  | Content                                                             |
|---------|---------------------------------------------------------------------|
| Name    | `Bubblewrap sandbox` (built-in), `Docker: node-20`, `Cage VM`       |
| Type    | Built-in / Wrapper                                                  |
| Used by | `Claude CLI, Codex`                                                 |
| Status  | `Available`, `Linux only`, `Executable not found: cage-agent`      |

- "Host" is implicit and not listed.
- Bubblewrap is listed, cannot be removed, and has no editable fields in v1. Its row shows the bwrap version and status.
- Removing an environment that agents use falls back explicitly: they are switched to Host, and the confirmation dialog
  names them.

### Wrapper dialog

The dialog reuses the `CustomMcpConfigurable.ServerDialog` patterns: a preset combo with a hint line, fields, a live
"Resolved:" preview and wrapped help text.

```text
Preset:      [ Docker container ▾ ]   (only when adding)
             Docker container · SSH host · Custom script
             hint: "Mounts the project at the same path; MCP via host.docker.internal"
Name:        [ Docker: node-20                 ]
Executable:  [ docker                        📁 ]
Arguments:   ┌─────────────────────────────────┐   Insert placeholder ▾
(one per     │ run                             │     {agentCommand}
 line)       │ -i                              │     {agentShellCommand}
             │ --rm                            │     {mcpPort}  {mcpUrl}
             │ -v                              │     $PROJECT_DIR$  {agentId}
             │ $PROJECT_DIR$:$PROJECT_DIR$     │
             │ …                               │
             │ {agentCommand}                  │
             └─────────────────────────────────┘
MCP host as seen from guest: [ 127.0.0.1 ]   ⓘ Use a tunnel ({mcpPort}) or
                                               shared network; see docs
[x] Forward AgentBridge-set environment variables to the agent
ⓘ The project must be at the same absolute path inside the guest.

Preview (Claude CLI, this project):
  docker run -i --rm -v /home/me/proj:/home/me/proj … claude --verbose …
  MCP: http://127.0.0.1:8642/mcp
```

- The preview has an agent combo, defaulting to the first agent that uses this environment, because the expanded
  `{agentCommand}` depends on the agent.
- Validation errors (missing `{agentCommand}`/`{agentShellCommand}`, unknown placeholder, executable not found) appear
  inline under the preview, and OK is disabled while any are present.
- Presets:
  - **Docker container**
  - **SSH host**: uses `{agentShellCommand}` and `-R {mcpPort}:127.0.0.1:{mcpPort}`
  - **Custom script**: `executable` + `$PROJECT_DIR$` + `{agentCommand}`

  There is no Cage preset. The docs link to a Cage example.

## Migration

- If `agentbridge.sandbox.<agentId>.enabled = true`, the agent's selection becomes `bwrap`. Migration runs once; the old
  key is read but not written afterwards.
- An agent with no selection stays on `host`.
- `SandboxSettingsSection` is replaced by `LaunchEnvironmentSection`. The bwrap preview logic moves into
  `BwrapEnvironment.wrap()`.

## UI/logic split (per AGENTS.md)

| UI (thin)                                   | Logic (unit-tested)                                                           |
|---------------------------------------------|-------------------------------------------------------------------------------|
| `LaunchEnvironmentSection.kt` (agent page)  | `LaunchEnvironmentResolver` (selection → environment, availability and compatibility reasons) |
| `LaunchEnvironmentsConfigurable.kt` (table) | `WrapperLaunchSpec` (`resolve` / `describe` / `validate`)                     |
| `WrapperEnvironmentDialog.kt`               | `WrapperPresets`, `ShellCommandQuoter` (for `{agentShellCommand}`)           |
| `LaunchPreviewFormatter` callers            | `LaunchPreviewFormatter` (one argument per line, secret masking)              |
