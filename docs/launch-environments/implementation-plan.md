# Implementation Plan and Status

Branch `feat/agent-launch-wrapper`. The first PR (draft) covers phases 0–4. Phase 5 is a follow-up PR.

## Phase 0: one launch abstraction — done

- `launch/` package with `LaunchEnvironment`, `LaunchRequest`, `HostEnvironment`, `BwrapEnvironment` and
  `WrapperEnvironment`.
- The three launch paths (`AcpClient.launchProcess`, `ClaudeClient.runSubprocess`, `CodexClient.launchAppServer`)
  resolve the agent's environment with `LaunchEnvironments.requireForAgent` and call `environment.wrap(request)`.
  - Each keeps its own `ProcessBuilder`. A shared process launcher would have changed Claude's injectable process
    factory and each path's stderr handling, for no gain.
- `BwrapSandbox` has a single `wrapCommand(command, binary, binds, projectDir)` entry point.
  - Its Javadoc now says the project is hidden.
  - Claude now passes the project directory too, as the other agents already did, so its project contents are hidden
    the same way.
- A selected environment that cannot be used stops the launch with an actionable message. Bubblewrap no longer falls
  back silently to running unsandboxed.

## Phase 1: MCP endpoint from the environment — done

- Every client takes the MCP host from the environment (`AcpClient.mcpHost()` / `mcpHttpUrl()`, `McpUrls`): Copilot
  (`session/new` and `mcp-config.json`), Codex, OpenCode (env JSON and `session/new`), Hermes, Vibe, Goose and Kiro.
  - Copilot and Codex used `localhost`. They now use `127.0.0.1`, which is what the server binds.
- `buildMcpStdioServer` refuses to run where the stdio bridge cannot work, so Goose and Kiro fail clearly instead of
  passing host Java paths to a VM.
- Only this machine supports the stdio bridge. Bubblewrap hides the IDE's Java runtime and the plugin jar (and the
  project, where Claude's config file was written), so the sandbox uses HTTP like the wrappers. This fixes Claude under
  bwrap, which had no working MCP connection, and blocks Junie there instead of letting it fail.
- Claude in the sandbox or a wrapper gets an inline HTTP `--mcp-config` JSON. No host temp file and no host Java path
  is passed.
  - **Open risk:** Claude's stdio bridge was chosen because the JDK HTTP server closes idle keep-alive sockets, which
    Claude reported as "MCP disconnected". The HTTP path may show this. A server-side fix (`Connection: close` on
    non-streaming responses) is a follow-up.
- In a wrapper, OpenCode's version is probed by running `opencode --version` through the same wrapper
  (`AcpClient.commandInLaunchEnvironment`), so v2 keeps its v2 configuration.
- `{mcpUrl}` carries the agent's real endpoint path, including a nested session's own path.

## Phase 2: wrapper environments — done

- `WrapperDefinition` (stored form) and `WrapperCommandBuilder` (validation, expansion, POSIX quoting via
  `CommandLineUtil.posixQuote`).
- `WrapperEnvironment`:
  - Resolves the wrapper executable by scanning the PATH directories directly, with `PATHEXT` on Windows
    (`BinaryDetector.findAllBinaryPaths`). The value is user input, so it never goes through a shell.
  - An executable that contains a placeholder (e.g. `$PROJECT_DIR$/launcher`) is checked only at launch.
  - Passes the agent binary name, or the custom path, through unresolved.
  - Skips host binary validation and PATH stripping.
- `LaunchEnvironmentSettings` (application level) stores the wrappers and per-agent selections, migrates the old
  toggles, and moves agents back to this machine when their wrapper is removed.
- `LaunchCompatibility`: Junie runs only directly on this machine (stdio only). Copilot and Kiro warn about home
  directory files in wrappers; Kiro and Goose warn that they need HTTP MCP wherever stdio is unavailable.
- Bubblewrap re-checks availability when it last failed, so installing it takes effect without an IDE restart.
- **Not done:** rejecting `fs/write_text_file` requests to absolute paths outside the project. This needs its own
  review of the ACP file-system handler and is tracked as a follow-up.

## Phase 3: settings UI — done

See [settings-ui.md](settings-ui.md). All nine CLI agent pages use `AgentLaunchSection`. The Launch Environments page
and the wrapper dialog are new. `SandboxSettings` and `SandboxSettingsSection` are removed.

## Phase 4: documentation and visibility — partly done

- **Done:** user guide `docs/getting-started/launch-environments.md`, including a Cage example marked untested.
- **Done:** the agent page answers "where does what run" in the Launch group.
- **Not done:** an "in <environment>" label in the chat header. Deferred until the layout of the agent pages is settled.
- **Not done:** a regression test that a denied MCP tool call runs nothing else. Denials already return an error and
  nothing falls back (`PsiBridgeService.checkPluginToolPermission`). The launch environment does not touch that path.

## Phase 5 (follow-up PR): reaching MCP through a host gateway

1. A per-project bearer token on `McpHttpServer`, required for non-loopback connections.
2. An opt-in bind address on the MCP server page.
3. The auth header in every agent's MCP config, verified per agent.
4. The token in `McpStdioProxy` requests.

## Tests

- `launch/WrapperCommandBuilderTest`: validation, expansion, the shell command and quoting.
- `launch/LaunchEnvironmentSettingsTest`: migration rules and cleanup when a wrapper is removed.
- `launch/LaunchCompatibilityTest`: blocked agents, warnings, MCP host and IPv6 URLs.
- `settings/launch/LaunchPreviewFormatterTest`.
- Client tests updated for MCP URLs from the environment, Claude's HTTP config, and Goose's additional arguments.

## Manual testing still needed

- Linux, Bubblewrap sandbox: Copilot (was tested before), Claude, Codex.
- Linux, Docker preset with `--network host`: Claude and Codex.
- SSH preset against a Linux host.
- macOS with Claude Cage: the reporter of #1357.
