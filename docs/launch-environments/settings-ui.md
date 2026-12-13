# Settings UI

## Problems with the old layout

- Every agent page ended with a "Sandbox (Experimental)" group: a bwrap status line, a checkbox and a command preview.
  It only worked on Linux, and its help text said the project was mounted, while the code hides it.
- "Additional arguments" was repeated on eight pages with slightly different wording. Two of them (Claude, Codex) were
  ignored by the client, and Goose had no field at all.
- A second launch mechanism added as another group or checkbox would have left the user to work out which one wins.

## Principles

1. **Define once, pick per agent.** Wrapper details live on one shared page. Agent pages have a single selector.
2. **One choice, no combinations.** An agent runs in exactly one environment, and nothing stacks. A wrapper script can
   still call bwrap itself.
3. **Always show what will run.** The command preview uses the same `LaunchEnvironment.wrap()` as the real launch.
4. **Explain, don't hide.** An environment that is unavailable (bwrap missing, executable not found) or incompatible
   (Junie in a wrapper) stays in the list and says why. Incompatible choices are rejected on Apply.
5. **Same controls, same place, on every agent page.** Launch controls come from one shared component, so all nine
   CLI agent pages behave and read identically.

## Settings tree

```text
AgentBridge
└── Agents
    ├── GitHub Copilot … Codex         (one page per CLI agent; each has a "Launch" group)
    ├── Built-in Agent (Koog)          (runs in the IDE; no "Launch" group)
    └── Launch Environments            (new: the shared list of places agents can run)
```

## Agent page: the "Launch" group (`AgentLaunchSection`)

This group replaces "Sandbox (Experimental)" and is the same on every CLI agent page:

```text
┌ Launch ──────────────────────────────────────────────────────────────────┐
│ Run in:  [ This machine            ▾ ]   Manage environments…             │
│ AgentBridge starts Claude CLI directly on this machine.                   │  description of the choice
│ ✗ Cannot be used here: bwrap is not installed …                           │  only when unavailable/blocked
│ ⚠ AgentBridge writes Copilot's agent definitions to ~/.copilot …          │  only when relevant
│ Additional arguments: [                                        ]          │  moved here from each page
│ ▸ Command preview                                                         │  collapsed by default
│ AgentBridge tools (file edits, run_command, run configurations) run on    │
│ this machine with your approvals. Claude CLI's own built-in tools run in  │
│ Docker.                                                                   │  answers "where does what run"
└───────────────────────────────────────────────────────────────────────────┘
```

- **Manage environments…** jumps to the Launch Environments page within the open Settings dialog.
- The list reloads whenever the page is shown, so an environment applied on the other page appears without reopening
  Settings.
- Changing the environment offers to restart running sessions of that agent.
- "Additional arguments" belongs to the launch, so it lives here. All nine clients now apply it; Claude, Codex and Goose
  did not before.
- Copilot's "Hide system PATH" checkbox stays on its page and says that it has no effect through a wrapper.

## Launch Environments page (`LaunchEnvironmentsConfigurable`)

- An intro paragraph explains the model: where the agent runs versus where AgentBridge runs.
- A table with the columns **Name**, **Used by** and **Status**:
  - **This machine (built-in)** is used by "All other agents".
  - **Bubblewrap sandbox (built-in)** shows ✓ Available or ✗ the reason.
  - User wrappers can be added, edited (also by double-click) and removed. Built-ins cannot be edited or removed.
- Removing a wrapper that agents use asks first and names those agents. On Apply they move back to this machine.
- A footnote lists the requirements: same project path, a reachable MCP port, and shared home directories for
  Copilot and Kiro.

### Wrapper dialog (`WrapperEnvironmentDialog`)

```text
Start from:  [ Launcher script (VM, sandbox tool) ▾ ]     only when adding
             hint for the preset
Name:        [ My VM ]
Executable:  [ /path/to/launcher ]
Arguments:   ┌──────────────────┐
             │ $PROJECT_DIR$    │
             │ {mcpPort}        │
             │ {agentCommand}   │
             └──────────────────┘
             Insert placeholder…                           popup with each placeholder explained
MCP host:    [ 127.0.0.1 ]                                 help: share the network or forward the port
┌ Preview ───────────────────────┐
│ For agent: [ Claude CLI ▾ ]    │                         preview depends on the agent
│ /path/to/launcher              │
│   /home/me/proj                │
│   8642                         │
│   claude …                     │
└────────────────────────────────┘
```

Validation problems (missing or duplicate command slot, unknown placeholder) appear in the preview and block OK.

## UI and logic separation

| UI (thin)                         | Logic (unit-tested)                                                         |
|-----------------------------------|-----------------------------------------------------------------------------|
| `AgentLaunchSection`              | `LaunchEnvironments`, `LaunchCompatibility`, `LaunchEnvironmentText`        |
| `LaunchEnvironmentsConfigurable`  | `LaunchEnvironmentSettings` (migration, selection cleanup)                  |
| `WrapperEnvironmentDialog`        | `WrapperCommandBuilder` (validate, expand, shell quoting), `WrapperPresets` |
| previews                          | `LaunchPreviewFormatter`                                                    |

## Migration

On first load, `LaunchEnvironmentSettings` reads the old `agentbridge.sandbox.<agentId>.enabled` keys:

- **On Linux**, an enabled agent moves to the Bubblewrap sandbox.
- **Elsewhere**, the toggle never had an effect, so the agent stays on this machine.
- The old keys are then removed.

Bubblewrap used to fall back silently to an unsandboxed launch when `bwrap` was missing. A selected environment that
cannot be used now stops the launch with a message that says how to fix it.

## Direction for agent pages

The agent pages have grown one field at a time, and Koog will add configuration that depends on which provider it
connects to. The Launch group is the first building block meant to keep the pages consistent. The proposed next steps,
not part of this PR, are:

1. **Shared sections for what every CLI agent has.** An "Installation" section (status, install hint, binary path)
   and an "Appearance" section (bubble color), built the same way as `AgentLaunchSection`. An agent page then reads
   *Installation → agent-specific → Launch → Appearance*, and only the agent-specific part differs between pages.
2. **Tabs for alternative configurations.** Copilot already uses tabs ("Configuration", "Billing Data"). Koog's
   per-provider settings fit the same pattern: one tab per configured provider connection, each built from shared
   sections, instead of one long page that shows or hides fields based on a combo box.
3. **Settings that apply to all agents** (timeouts, startup instructions, launch environments) stay on the Agents group
   page or its shared child pages, never repeated on each agent page.
