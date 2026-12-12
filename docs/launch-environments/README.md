# Launch Environments (plan)

Status: **implemented in a draft PR** (see [implementation-plan.md](implementation-plan.md) for what is done and what
is not). Tracking issue: [#1357](https://github.com/catatafishen/agentbridge/issues/1357). User guide:
[getting-started/launch-environments.md](../getting-started/launch-environments.md).

Let users run any agent CLI (Claude Code, Codex, Copilot, OpenCode, Kiro, …) through a wrapper. The wrapper can be a
Linux VM such as Claude Cage, a container, an ssh host or bubblewrap. AgentBridge's MCP server, approvals, diff review
and IDE tools stay on the host.

## Documents

| File                                                 | Contents                                                                  |
|------------------------------------------------------|---------------------------------------------------------------------------|
| [current-state.md](current-state.md)                 | How agents are launched and wired to MCP today, with code references     |
| [design.md](design.md)                               | The `LaunchEnvironment` abstraction, MCP reachability, paths and security |
| [settings-ui.md](settings-ui.md)                     | Settings pages and dialogs, migration from the bwrap checkbox             |
| [implementation-plan.md](implementation-plan.md)     | Phases, the commits in each phase, tests and acceptance criteria          |

## Goals

1. **One mechanism for every agent.** A launch environment is defined once and can be selected for any agent that can
   run in it. Cage, Docker and ssh are configurations of that mechanism, not code paths.
2. **Bubblewrap becomes one launch environment**, not a separate feature with its own checkbox.
3. **AgentBridge tools stay on the host.** `run_command`, run configurations, file edits, ACP `terminal/*` and `fs/*`
   requests all run on the host and go through the existing approvals. A denied call returns an error. It never falls
   back to another execution path.
4. **The agent's built-in tools run wherever the launcher put the agent.** For Claude in Cage, `Bash` runs in the VM.
5. **Per-project MCP binding still holds** when several IDE windows are open. Each project keeps its own MCP endpoint.
6. **Settings get simpler, not more complicated.** Each agent page has a single "Run in" selector instead of a growing
   list of checkboxes.

## Non-goals (v1)

- Cage-specific code or presets that depend on Cage internals. Cage gets a documentation example.
- Translating paths when the project is at a different path in the guest. v1 requires the project to be at the
  **same absolute path** inside the guest. The design leaves room for a `PathMapper` later.
- Opening the MCP server to the network. v1 keeps the loopback-only bind and relies on the wrapper to forward the port.
  Token authentication is planned for a later phase, before any non-loopback bind is allowed.
- Copying agent home-directory state (`~/.copilot`, `~/.kiro`, `~/.claude`) into the guest. The wrapper is responsible
  for it, and the compatibility check warns about it.

## Testing constraint

The maintainers develop on Linux and occasionally test on Windows. macOS and Cage cannot be tested here. Everything
generic is unit-tested, and bwrap, Docker and ssh are tested manually on Linux. Cage validation depends on the
reporter, as stated in the issue.

## Decisions (confirmed)

| #  | Question                                                                    | Decision                                                                                             |
|----|-----------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------|
| D1 | Name shown to users                                                         | "Launch environment" in settings, "Run in" on agent pages                                            |
| D2 | Should bwrap be an entry in the same selector?                              | Yes. One environment per agent, chosen by the user. A custom wrapper can call bwrap itself if needed |
| D3 | Where are environments defined?                                             | Once, on a shared *Agents → Launch Environments* page. Agent pages only choose one                   |
| D4 | Scope of the selection                                                      | Application level, the same as today's sandbox toggle. A per-project override can come later        |
| D5 | Do custom environments always use HTTP MCP instead of the stdio `java -jar` proxy? | Yes. Agents that cannot use HTTP MCP are shown as incompatible, with a reason                 |
