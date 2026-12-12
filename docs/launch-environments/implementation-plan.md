# Implementation Plan

All work goes on `feat/agent-launch-wrapper` as a series of commits, in line with the "do not fan out branches" rule.
Phases 0–4 make up the first PR, which references #1357. Phase 5 is a separate follow-up PR after the first one is
merged.

Every phase must leave `build_project` and `run_tests` green, with no new Sonar issues.

## Phase 0: one launcher, no behaviour change

1. Add the `launch/` package with `LaunchEnvironment`, `LaunchRequest`, `LaunchPlan`, `McpEndpoint`, `HostEnvironment`
   and `BwrapEnvironment`. `BwrapEnvironment` delegates to `BwrapSandbox`.
2. Add `AgentProcessLauncher`. Route `ClaudeClient.runSubprocess`, `CodexClient.launchAppServer` and
   `AcpClient.launchProcess` through it.
3. Remove the duplicated `BwrapSandbox.wrap` / `wrapCommand` call sites. Fix the bwrap help text and Javadoc so that
   they say the project is hidden.

**Tests:**

- Host passthrough.
- The bwrap plan equals the old `BwrapSandbox` output for the same inputs (golden lists).
- The launcher applies the plan's cwd and env overrides.

## Phase 1: MCP endpoint from the environment

1. Replace the hardcoded `localhost` / `127.0.0.1` with `environment.mcpEndpoint(port, path)` in:
   - Copilot (`session/new` and `mcp-config.json`)
   - Codex (`-c` URL)
   - OpenCode (env JSON and `session/new`)
   - Hermes, Vibe, Goose, Kiro
   - `AcpClient.buildMcpHttpServerJson`
   - nested-session paths
2. Claude: when the environment is not the host, pass an HTTP server entry as inline `--mcp-config` JSON. First check
   that the oldest supported CLI accepts a JSON string for this flag. If it does not, fall back to a file at a path the
   guest can see, and document that requirement.
3. Add `AgentLaunchTraits` to each client (`supportsHttpMcp`, `writesHostHomeConfig`, `needsEnvForwarding`).

**Tests:**

- The MCP JSON each client generates uses the endpoint host.
- Claude chooses HTTP for non-host environments.
- A trait-based incompatibility reason is produced for Junie.

**Manual (Linux):** Claude and Copilot under bwrap. This should fix the probable Claude + bwrap MCP failure; record the
before and after behaviour in the commit message.

## Phase 2: wrapper environments

1. `WrapperLaunchSpec` (stored form with macros) with `validate`, `resolve` and `describe`, following
   `CustomMcpLaunchSpec`.
2. `ShellCommandQuoter` for `{agentShellCommand}` (POSIX single-quote escaping). Use the `AuthCommandBuilder` pattern;
   extract it if it is shareable.
3. `WrapperEnvironment`:
   - Skips host-side binary validation and uses the bare binary name unless a custom path is set.
   - Resolves the wrapper executable through PATH, and through `findExecutableInWindowsPath` on Windows.
4. `LaunchEnvironmentSettings` (application-level `PersistentStateComponent`, `agentbridgeLaunchEnvironments.xml`):
   - Stores the wrapper definitions and an agent → environment-id map.
   - Migrates the old `agentbridge.sandbox.<id>.enabled` keys once.
5. Reject `fs/write_text_file` requests to absolute paths outside the project and the allowed external directories
   (covers the case where the guest uses a different path namespace).

**Tests:**

- Placeholder expansion: argv splice, the shell string, ports, `$PROJECT_DIR$` without a project.
- Quoting edge cases: spaces, quotes, `$`, newlines.
- Validation: neither or both command placeholders present, unknown token.
- Migration.
- Removing an environment that is in use falls back to Host.
- Secret masking.

## Phase 3: settings UI

1. `LaunchEnvironmentSection.kt` replaces `SandboxSettingsSection` on all 9 agent pages.
2. `LaunchEnvironmentsConfigurable.kt` under *Agents*, with the table and `WrapperEnvironmentDialog.kt` (presets:
   Docker, SSH, Custom script).
3. Register the page in `plugin.xml` and remove the stale "Removed: sandbox …" comment.

**Tests:** the logic classes listed in [settings-ui.md](settings-ui.md) (resolver precedence, compatibility reasons,
preview formatting). The UI classes stay thin.

## Phase 4: documentation and visibility

1. User documentation, `docs/getting-started/launch-environments.md`:
   - Docker and ssh walkthroughs.
   - The same-path rule.
   - How to reach MCP (shared network, tunnel).
   - A **Cage example, marked untested by the maintainers**.
2. Update `docs/ARCHITECTURE.md`, `docs/ADDING-A-NEW-AGENT.md` (declare `AgentLaunchTraits`) and
   `docs/TOOL-GUARDRAILS.md` (built-in tools run in the guest).
3. Show a small "in <env>" label in the session/agent header when the agent is not running on the host, so the user
   can see where built-in tools run.
4. Add a regression test that a denied MCP tool call returns an error and that nothing else runs.

## Phase 5 (follow-up PR): reaching MCP through a host gateway

1. Per-project bearer token on `McpHttpServer`, required for non-loopback connections.
2. Opt-in bind address on the MCP server page.
3. Auth header in every agent's MCP config, verified per agent. Agents that cannot send it are marked incompatible
   with gateway mode.
4. Add the token to the `McpStdioProxy` health check and its POSTs as well.

## Cleanup in this PR (clean as you code)

These must be checked with `find_references` / git blame before removal:

- `McpInjectionMethod`
- `ProfileBasedAgentConfig.buildAcpProcess`, `prepareForLaunch` and `resolveMcpTemplate`
- `CommandOverrideAgentConfig`
- `ActiveAgentManager.getCustomAcpCommand`

Remove them, or record them in `.agent-work/clarity-backlog.md` if they are out of scope.

## Acceptance criteria for the first PR

- [ ] With every agent on Host, the generated commands and configs are identical to `master`.
- [ ] Bwrap selections migrate automatically, and Copilot under bwrap behaves as it does today.
- [ ] A Docker wrapper on Linux, with the same-path mount and `--network host`, runs Claude and Codex. Their MCP tools
  show filled chips, and the approval prompts appear in the IDE.
- [ ] An ssh wrapper with `-R {mcpPort}` works against a Linux host (manual).
- [ ] Junie shows as incompatible with wrappers, with a reason. Copilot and Kiro show the home-directory warning.
- [ ] A denied `run_command` returns an error, and the test proves nothing else ran.
- [ ] The PR description and issue comment say clearly that the macOS + Cage setup is untested and ask the reporter to
  validate it.
