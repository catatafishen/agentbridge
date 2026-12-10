# Agent Definition Formats

Different ACP agents support custom agent definitions with tool filtering, but use different formats. This is a
reference for people adding or maintaining an agent integration; see [ADDING-A-NEW-AGENT.md](ADDING-A-NEW-AGENT.md)
for the full checklist.

## Copilot CLI

**Location**: `~/.copilot/agents/*.md`  
**Format**: YAML frontmatter with `tools:` array

```yaml
---
name: intellij-explore
description: "Fast codebase explorer using IntelliJ code intelligence"
model: claude-haiku-4.5
tools:
  - agentbridge/read_file
  - agentbridge/search_text
  - agentbridge/search_symbols
  - agentbridge/get_file_outline
  - agentbridge/list_project_files
---

System prompt goes here...
```

**Bundled Agents**:

- `intellij-explore.md` — fast codebase exploration (read-only MCP tools)
- `ide-task.md` — task execution with IntelliJ tools

**Status**: ✅ Working (agent definitions loaded), but built-in tool filtering is broken
([bug #556](https://github.com/github/copilot-cli/issues/556))

## OpenCode

**Version**: OpenCode 2.0 or newer; AgentBridge refuses to start OpenCode 1.

**Location**: `.opencode/agents/*.md` (or `agent/`, `mode/`, `modes/`) in the project or in `~/.config/opencode/`,
or the `agents` key of `opencode.json`. OpenCode reads these itself; AgentBridge does not scan them.

**Format**: YAML frontmatter with a `permissions:` list of rules. The OpenCode 1 `permission:` map is still accepted
and converted by OpenCode.

```yaml
---
description: "Fast codebase explorer"
mode: subagent
permissions:
  - { action: "*", resource: "*", effect: deny }
  - { action: agentbridge_read_file, resource: "*", effect: allow }
---

System prompt goes here...
```

Rules are last-match-wins. An agent's own rules come after the global ones, so an agent can allow again a tool that
AgentBridge denies globally. AgentBridge tools are named `agentbridge_<tool>`.

**What AgentBridge sends** (in `OPENCODE_CONFIG_CONTENT`, read after the user's config):

- Global rules that deny OpenCode's own `read`, `edit`, `glob`, `grep`, `shell`, `websearch`, `webfetch` and
  `question` tools, because they bypass the IDE.
- Its MCP server.
- An `explore` sub-agent that replaces OpenCode's own: OpenCode's `explore` works only through the tools denied above.
  Its prompt is `agents/opencode/explore-prompt.md`, and it may use only AgentBridge's read-only tools.

**Status**: ✅ Working

## Junie CLI

**Location**: Not supported  
**Format**: N/A

**Status**: ❌ No agent definition support. No built-in tool filtering. All tools auto-execute without permission
requests.

**Workaround**: Prompt engineering via `session/message` startup instructions.
See [JUNIE-TOOL-WORKAROUND.md](JUNIE-TOOL-WORKAROUND.md).

## Kiro CLI

**Location**: `.agent-work/.kiro/agents/*.json`  
**Format**: JSON configuration with `tools` and `allowedTools` arrays

```json
{
  "name": "intellij-agent",
  "tools": [
    "web_search",
    "@agentbridge"
  ],
  "allowedTools": [
    "@agentbridge/read_file",
    "web_search"
  ]
}
```

**Bundled Agents**:

- `intellij-agent` — created dynamically by the plugin

**Status**: ⚠️ **Experimental** (agent definitions supported via `allowedTools`, but hangs on non-allowed tool prompts)

## Hermes Agent

**Location**: `~/.hermes/skills/*` (skills, not agent definitions)  
**Format**: N/A — Hermes does not use ACP-side agent-definition files for tool filtering. Tool gating happens through
Hermes's own toolset/skill system in `~/.hermes/config.yaml`.

**Bundled Agents**: 0 (Hermes integrates as a single agent; sub-agents are spawned via its own `delegate_task` tool, not
ACP-level agent definitions)

**MCP Tool Prefix**: `mcp_agentbridge_` (Hermes names MCP tools as `mcp_<server>_<tool>`)

**Status**: ✅ Working (HTTP MCP server injected via `session/new`; requires `hermes acp --accept-hooks` because the
plugin launches Hermes without a TTY for hook prompts)

## Mistral Vibe

**Location**: Not yet investigated  
**Format**: N/A — Vibe's agent definition support has not been investigated yet.

**Bundled Agents**: 0

**MCP Tool Prefix**: `agentbridge_` (Vibe names MCP tools as `{server_name}_{tool_name}`)

**Status**: ⚠️ **Experimental** (basic ACP integration works; permission requests and agent definitions not yet tested)

## Summary Table

| Agent    | MCP Tool Prefix    | Agent Definition Support          | Tool Filtering Format                                      | Permission Requests     | Bundled Agents                      | Status                     |
|----------|--------------------|-----------------------------------|------------------------------------------------------------|-------------------------|-------------------------------------|----------------------------|
| Copilot  | `agentbridge-`     | ✅ `~/.copilot/agents/*.md`       | YAML array: `tools: [tool1, tool2]`                        | ✅ For write tools      | 2 (intellij-explore, intellij-task) | Working (filtering broken) |
| OpenCode | `agentbridge_`     | ✅ `.opencode/agents/*.md` or JSON | YAML list: `permissions: [{action, resource, effect}]`     | ✅ Yes                  | 1 (explore, replaces OpenCode's)    | ✅ Working (2.0+)          |
| Junie    | `agentbridge-`     | ❌ No support                     | N/A                                                        | ❌ No (auto-executes)   | 0                                   | Prompt workaround only     |
| Kiro     | `@agentbridge/`    | ✅ `.agent-work/.kiro/agents/`    | JSON: `allowedTools: ["tool1"]`                            | ⚠️ Hangs on prompts     | 1 (intellij-agent)                  | ⚠️ Experimental (hangs)    |
| Hermes   | `mcp_agentbridge_` | ❌ No ACP-side definitions        | N/A (gating via `~/.hermes/config.yaml` toolsets/skills)   | ✅ Via `--accept-hooks` | 0 (sub-agents via `delegate_task`)  | ✅ Working                 |
| Vibe     | `agentbridge_`     | ❌ Not yet investigated           | N/A                                                        | ⚠️ Not yet tested       | 0                                   | ⚠️ Experimental            |
