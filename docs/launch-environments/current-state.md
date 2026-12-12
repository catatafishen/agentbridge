# Current State: Launching Agents and Wiring MCP

Snapshot as of `origin/master` 6a4322e1c. Paths are relative to
`plugin-core/src/main/java/com/github/catatafishen/agentbridge/`. Line numbers will drift; the symbol names won't.

## Three separate process launch paths

`ActiveAgentManager.start()` picks a client based on `AgentProfile.transportType`. Three code paths start an agent process:

| Path        | Code                                                     | Process model             | Bwrap applied by                                         |
|-------------|----------------------------------------------------------|---------------------------|----------------------------------------------------------|
| Claude CLI  | `client/claude/ClaudeClient.runSubprocess()`             | One process per prompt    | `BwrapSandbox.wrapCommand(cmd, bin, binds)` (no project dir) |
| Codex       | `client/codex/CodexClient.launchAppServer()`             | Long-lived `app-server`   | `BwrapSandbox.wrap(pb, bin, binds, projectPath)`        |
| ACP clients | `client/acp/AcpClient.launchProcess()` (+ subclass hooks) | Long-lived ACP over stdio | `BwrapSandbox.wrap(pb, bin, binds, cwd)`                |

The ACP subclass hooks are `beforeLaunch`, `buildCommand`, `finalizeCommand` and `buildEnvironment`. Every path sets
the working directory to the project base path, uses `ShellEnvironment.getEnvironment()` and then applies bwrap if it
is enabled.

There is no shared launch abstraction. `BwrapSandbox` is the only command decorator, and it is called with two
different signatures from three places.

## How MCP reaches each agent

The host MCP server (`services/McpHttpServer`) runs one instance per project, each on its own port. It binds to
**`127.0.0.1` only**, and the bind address cannot be configured. There is **no authentication**: the only checks are
the loopback bind and an `Origin` check on stateless requests.

| Agent    | How it is told about MCP                                                                | Transport                   |
|----------|-----------------------------------------------------------------------------------------|-----------------------------|
| Claude   | `--mcp-config <project>/.agent-work/mcp-configs/agentbridge-mcp-*.json`                 | stdio: host `java -jar mcp-server.jar` |
| Codex    | `-c mcp_servers.agentbridge.url=http://localhost:<port>/mcp`                            | HTTP                        |
| Copilot  | `session/new` `mcpServers`, plus a merge into `~/.copilot/mcp-config.json`              | HTTP (`localhost`)          |
| OpenCode | v2: `OPENCODE_CONFIG_CONTENT` env var (remote URL); v1: `session/new`                   | HTTP (`127.0.0.1`)          |
| Hermes   | `session/new`                                                                           | HTTP (`127.0.0.1`)          |
| Vibe     | `session/new`                                                                           | HTTP (`127.0.0.1`)          |
| Goose    | `session/new`                                                                           | HTTP if advertised, else stdio |
| Kiro     | `session/new`                                                                           | HTTP if advertised and version allows, else stdio |
| Junie    | `session/new`                                                                           | stdio                       |

The stdio proxy (`bridge/McpStdioLaunch`, `mcp-server/.../McpStdioProxy`) runs the IDE's `java` binary against a jar
path on the host. It also hardcodes `http://127.0.0.1:<port>`. Neither the binary nor the jar exists in a VM or container.

`McpInjectionMethod` and `ProfileBasedAgentConfig.buildAcpProcess` / `prepareForLaunch` / `resolveMcpTemplate` are
**not used by any production launch**: each client wires MCP by hand. The plan does not build on them. Cleaning them up
is listed in the implementation plan.

## Host paths the agent sees

- The process working directory, plus `cwd` in ACP `session/new` / `load` / `resume` and in Codex `thread/start`.
- The `--mcp-config` file path and the `java` and jar paths inside that file (Claude, and stdio agents).
- Files written into the host home directory before launch: `~/.copilot/agents/*.md`, `~/.copilot/mcp-config.json`
  and `~/.kiro/agents/intellij-task.json`.
- Files written into the project: `.junie/allowlist.json`.
- Session state used for resume and cross-agent switching: `~/.claude/projects/<encoded host path>`,
  `~/.codex/sessions`, `~/.copilot/session-state` and `~/.kiro/sessions`. The exporters write the host `cwd`.
- `File: <uri>` references in prompts.

## Host interpretation of paths the agent sends

Every incoming path is treated as a host path:

- MCP file tools go through `psi/ToolUtils.resolveVirtualFile`.
- Review and diff state uses `psi/review/AgentEditSession.toAbsolutePath`.
- ACP `fs/*` requests go through `client/acp/AcpFileSystemHandler.resolveAbsolutePath`.
- ACP tool-call `locations` drive "follow agent".
- The `cwd` in ACP `terminal/create` is used as a host directory.

If the guest sees a different path namespace, lookups fail. Worse, `fs/write_text_file` could create files at the
guest path on the host. That is why v1 requires the project to be at the same path in the guest.

## Approval and denial

`PsiBridgeService.checkPluginToolPermission` applies ALLOW, ASK or DENY. A denial is returned to the agent as an error
(`"Error: Permission denied …"`). Hooks can also deny a call. Nothing falls back to another execution path. What the
agent does next is outside the plugin's control.

## Tool-chip origin indicator

`services/ToolCallTracker` matches tool calls reported over ACP with MCP calls that AgentBridge actually executed. When a
call is matched, `ToolChipComponent.setMcpHandled()` switches the chip from an outline circle to a filled one. An agent
in a guest still calls the host MCP server, so its calls keep matching.

## Findings worth fixing regardless of this feature

1. **Claude, Junie and stdio fallbacks probably fail under bwrap.** This is inferred from the code and has not been
   tested. Claude is wrapped without the project directory, bwrap mounts an empty tmpfs over the project and uses
   `--chdir /tmp`, and the JBR and plugin jar are not bound. That makes the `--mcp-config` file and the stdio proxy
   unavailable inside the sandbox. HTTP-MCP agents such as Copilot are unaffected. Confirmed in review; fixed in this
   PR by treating the sandbox like a wrapper for MCP (HTTP only), which also blocks Junie there.
2. **The bwrap help text is wrong.** `SandboxSettingsSection` and the `BwrapSandbox.wrap` Javadoc say the project is
   mounted. The code hides it so that the agent has to go through MCP.
3. **Dead configuration code.** `McpInjectionMethod`, `ProfileBasedAgentConfig.buildAcpProcess`, `prepareForLaunch`,
   `CommandOverrideAgentConfig` and `ActiveAgentManager.getCustomAcpCommand` are not used to launch anything.
4. **Windows binary resolution exists only for custom MCP servers.** `CustomMcpStdioClient` resolves `npx` to `npx.cmd`
   through `PathEnvironmentVariableUtil.findExecutableInWindowsPath`. Wrapper commands need the same resolution.
