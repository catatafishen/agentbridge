# Design: Launch Environments

## Concepts

| Term                   | Meaning                                                                                                    |
|------------------------|------------------------------------------------------------------------------------------------------------|
| **Launch environment** | Where an agent process runs: on the host, in bwrap, or through a custom wrapper (VM, container, ssh)       |
| **Guest**              | The world inside a non-host environment. The agent's built-in tools run here                               |
| **Host**               | The IDE machine. AgentBridge MCP tools, approvals, `fs/*`, `terminal/*` and run configurations run here    |
| **MCP endpoint**       | The URL the guest uses to reach this project's MCP server                                                  |

## Core abstraction

```java
/** Where and how an agent process is started. Implementations are stateless; settings come in the spec. */
public sealed interface LaunchEnvironment permits HostEnvironment, BwrapEnvironment, WrapperEnvironment {

    String id();

    String displayName();

    /** Null if usable; otherwise a user-facing reason ("Linux only", "wrapper command is empty"). */
    @Nullable String unavailableReason();

    /** Null if the agent can run here; otherwise why not (e.g. "Junie supports only stdio MCP"). */
    @Nullable String incompatibilityReason(AgentLaunchTraits traits);

    /** Host-side MCP endpoint as the guest must address it. */
    McpEndpoint mcpEndpoint(int hostPort, String path);

    /** Wrap the agent command. Pure; used by both the real launch and the settings preview. */
    LaunchPlan wrap(LaunchRequest request);
}

record LaunchRequest(List<String> agentCommand, Path workingDir, Map<String, String> agentEnv,
                     Path projectDir, String agentId, List<Path> agentConfigDirs) {}

record LaunchPlan(List<String> command, Path workingDir, Map<String, String> envOverrides) {}

record McpEndpoint(String host, int port, String path) { String url(); }

record AgentLaunchTraits(boolean supportsHttpMcp, boolean writesHostHomeConfig, boolean needsEnvForwarding) {}
```

- `HostEnvironment` passes the command through unchanged and uses `127.0.0.1`.
- `BwrapEnvironment` wraps the existing `BwrapSandbox` logic. Bwrap shares the network namespace, so the endpoint is
  `127.0.0.1`.
- `WrapperEnvironment` expands a user-defined template (below).

### One launcher instead of three

All three launch paths (`ClaudeClient.runSubprocess`, `CodexClient.launchAppServer`, `AcpClient.launchProcess`) go
through a new `AgentProcessLauncher`:

```text
client builds agent argv + env  ->  environment.wrap(request)  ->  ProcessBuilder  ->  ClientProcessRegistry
```

Phase 0 extracts this without changing behaviour. It removes the duplicated bwrap calls and the two different
`BwrapSandbox` signatures. It also makes the settings preview and the real launch share one function.

### Where MCP URLs come from

Each client currently hardcodes `localhost` or `127.0.0.1`. Instead, every client asks for
`environment.mcpEndpoint(port, path)`. That covers Copilot `session/new` and its `mcp-config.json`, the Codex `-c` flag,
OpenCode's env JSON, Hermes, Vibe, Goose, Kiro, `AcpClient.buildMcpHttpServerJson` and nested-session paths. This is
the only per-agent change most clients need.

When the environment is not the host, Claude uses an **HTTP** server entry. It passes that entry as **inline JSON** to
`--mcp-config`, which avoids writing a host temp file the guest cannot read. Before relying on inline JSON, check that
the oldest supported Claude CLI accepts a JSON string for this flag. If it does not, write the file and require it to be
reachable at the same path in the guest. Using HTTP for Claude under bwrap also fixes the probable bwrap bug in
[current-state.md](current-state.md).

## Custom wrapper specification

These definitions are stored at application level. The stored form keeps macros, so it can be moved between machines.
Resolution and description follow the `CustomMcpLaunchSpec` pattern: `resolve()` throws on problems, while
`describe()` never throws and is used for the preview.

| Field                  | Example (Docker)                                    | Notes                                                                      |
|------------------------|-----------------------------------------------------|----------------------------------------------------------------------------|
| `name`                 | `Docker: node-20`                                   | Shown in the "Run in" selector                                             |
| `executable`           | `docker`                                            | Resolved through PATH; on Windows, through `findExecutableInWindowsPath`   |
| `arguments` (one per line) | `run`, `-i`, `--rm`, `-v`, `$PROJECT_DIR$:$PROJECT_DIR$`, `-w`, `$PROJECT_DIR$`, `node-20`, `{agentCommand}` | Placeholders below |
| `mcpHost`              | `host.docker.internal`                              | The host address as seen from the guest. Default `127.0.0.1` (tunnel or shared network) |
| `forwardEnv`           | on                                                  | Pass the plugin's explicit env overrides (e.g. `OPENCODE_CONFIG_CONTENT`) into the guest |
| `workingDir`           | `$PROJECT_DIR$` (default)                           | Working directory of the wrapper process on the host                       |

### Placeholders

| Placeholder               | Expands to                                                                                                   |
|---------------------------|--------------------------------------------------------------------------------------------------------------|
| `{agentCommand}`          | The agent argv, inserted as **separate arguments**. Use it for `docker run …` and local scripts              |
| `{agentShellCommand}`     | One shell-quoted string: `export K='V'; cd '<dir>'; '<bin>' '<arg>' …`. Use it for `ssh host …`, `bash -lc`, `limactl shell` |
| `{mcpUrl}` / `{mcpPort}`  | The endpoint for this project, e.g. for `ssh -R {mcpPort}:127.0.0.1:{mcpPort}`                               |
| `$PROJECT_DIR$`           | The project base path (same macro as custom MCP servers)                                                     |
| `{agentId}`               | `claude-cli`, `copilot`, … so one script can switch on the agent                                             |

Validation rules:

- Exactly one of `{agentCommand}` or `{agentShellCommand}` must be present.
- An unknown `{…}` token is an error.
- `$PROJECT_DIR$` without a project is an error, as it already is in `CustomMcpLaunchSpec`.

**Agent binary inside the guest.** The host binary path, such as `/usr/local/bin/claude`, does not exist in the guest.
With a wrapper selected, the agent's command starts with the **bare binary name** (`claude`, `codex`, `copilot` …),
unless the user set a custom binary path on the agent page. In that case the custom path is used as written and is
treated as a guest path. Host-side binary validation (`AcpClient.validateResolvedBinary`, `ProfileBinaryDetector`) is
skipped for wrapped launches. The status line says "checked at launch inside <environment>".

**Environment.** The full host shell environment is never forwarded. Only the overrides the plugin sets explicitly
are forwarded, through `{agentShellCommand}` exports or `-e` arguments the user adds. Secrets in those overrides are
masked in the preview.

### Cage example (documentation only)

Cage is driven by a launcher script the user writes. The example in the docs will look like this:

```text
executable: /Users/me/bin/cage-agent
arguments:  $PROJECT_DIR$
            {mcpPort}
            {agentCommand}
mcpHost:    <host address Cage exposes to the VM>
```

How Cage mounts the project and forwards ports is for the reporter to confirm. We cannot test it.

## Reaching the MCP server from the guest

| Option                             | Requires                                                     | v1?                                             |
|------------------------------------|--------------------------------------------------------------|-------------------------------------------------|
| Shared network (bwrap, `docker --network host` on Linux) | nothing                                | yes                                             |
| Reverse tunnel (`ssh -R`, VM port forward) | the wrapper sets it up with `{mcpPort}`              | yes                                             |
| Host gateway (`host.docker.internal`, VM gateway IP) | the server must accept non-loopback connections | **no**. This needs authentication first (phase 5) |

Phase 5 adds:

- A random bearer token per project, generated by the plugin. It is required on every MCP request when the server
  accepts more than loopback connections, and it is always sent by the plugin's own configs.
- An opt-in bind address on the MCP server page. It defaults to loopback and offers interfaces from
  `NetworkInterface`. This is not `0.0.0.0` by default.
- A header for each agent's MCP config:
  - Claude: `headers` in the JSON.
  - ACP: `headers` on `McpServerHttp`.
  - Codex: a `bearer_token_env_var` / `http_headers` config key.
  - OpenCode: `headers` on remote servers.

  Each of these is to be verified per agent. An agent that cannot send headers is incompatible with gateway-mode
  environments.

## Paths

v1 has one rule: **the project must be mounted at the same absolute path in the guest**. The wrapper dialog explains
this, and the Docker preset mounts `$PROJECT_DIR$:$PROJECT_DIR$`.

Later, a `PathMapper(hostPrefix, guestPrefix)` on the environment would be applied:

- **Host to guest:** process `cwd`, ACP/Codex `cwd` params and prompt `File:` URIs.
- **Guest to host:** MCP tool path arguments (`ToolUtils.resolveVirtualFile`), `AcpFileSystemHandler`, tool-call
  `locations` and `terminal/create` `cwd`.

Unmapped absolute guest paths in `fs/write_text_file` would be rejected rather than created on the host. That rejection
is worth adding in v1 too, for paths outside the project and the allowed external directories.

## Agent compatibility in custom wrappers (v1)

| Agent    | MCP in guest                                            | Host-side state it depends on                                  | v1 status                               |
|----------|---------------------------------------------------------|-----------------------------------------------------------------|-----------------------------------------|
| Claude   | HTTP, inline `--mcp-config`                             | `~/.claude` for resume, which the guest provides                | **Supported**; target of #1357           |
| Codex    | HTTP `-c` flag                                          | `~/.codex`, which the guest provides                            | Supported                               |
| OpenCode | HTTP via env JSON (needs `forwardEnv`)                  | none                                                            | Supported                               |
| Hermes, Vibe | HTTP in `session/new`                               | none                                                            | Supported                               |
| Goose    | HTTP if advertised                                      | none                                                            | Supported when it advertises HTTP       |
| Copilot  | HTTP in `session/new`                                   | writes `~/.copilot/agents/*.md` and `mcp-config.json` on the **host** | Warning: the guest home must contain them |
| Kiro     | HTTP if version allows                                  | writes `~/.kiro/agents/intellij-task.json` on the **host**      | Warning, as for Copilot                 |
| Junie    | stdio only                                              | `.junie/allowlist.json` in the project                          | **Incompatible** until it supports HTTP  |
| Koog     | runs in the IDE                                         | n/a                                                             | Not applicable (selector hidden)        |

Cross-agent session switching (the exporters write into host home directories) is not supported for wrapped agents in
v1. The UI says so.

## Execution locality and approvals

Nothing changes on the host side, and that is intentional:

- MCP tool calls are executed by the host plugin and pass through `checkPluginToolPermission` and the hooks. A denial
  is returned as a tool error.
- ACP `terminal/*` and `fs/*` requests are handled on the host, as today.
- The agent's built-in tools (Claude `Bash`, Codex shell if enabled) run in the guest. The plugin does not see or
  approve them. Their chips stay outline-circle, which is what that indicator already means.

A regression test covers "denied tool call returns an error and nothing else runs".

## Security notes

- A wrapper is arbitrary code chosen by the user, at the same trust level as the binary path field. It is only run when
  the user selects it, never automatically.
- v1 does not widen the MCP server's network exposure at all.
- The preview masks env values whose names look like secrets (`*TOKEN*`, `*KEY*`, `*SECRET*`).
