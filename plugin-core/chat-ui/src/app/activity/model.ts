/**
 * What the agent is doing, as `GET /api/v1/activity` (recent tool calls) and
 * `GET /api/v1/activity/session` (its plan, tasks and session files) send it.
 */

export type ToolStatus = 'running' | 'complete' | 'failed';

export interface ToolCall {
    readonly id: number;
    readonly title: string;
    /** The MCP tool's id, e.g. `read_file`. */
    readonly tool: string;
    readonly kind: string | null;
    readonly status: ToolStatus;
    /** Epoch milliseconds. */
    readonly started: number;
    /** Absent while it runs. */
    readonly durationMs: number | null;
    /** How many hook stages ran around it. */
    readonly hooks: number;
}

export interface HookStage {
    readonly trigger: string;
    readonly script: string;
    readonly outcome: string;
    readonly durationMs: number;
    readonly detail: string | null;
}

export interface ToolCallDetail extends ToolCall {
    readonly input: string;
    /** The input before a hook changed it; null when no hook did. */
    readonly originalInput: string | null;
    readonly output: string;
    readonly hookStages: readonly HookStage[];
}

export interface Plan {
    readonly markdown: string;
    readonly truncated: boolean;
    /** Checked and all Markdown task items (`- [x]`, `- [ ]`); both 0 when it has none. */
    readonly done: number;
    readonly total: number;
}

export interface Todo {
    readonly id: string;
    readonly title: string;
    readonly description: string | null;
    /** pending, in_progress, blocked or done; others are shown as sent. */
    readonly status: string;
}

export interface SessionFile {
    readonly path: string;
    /** Bytes; -1 when unknown. */
    readonly size: number;
    readonly modified: number;
}

export interface SessionContent {
    /** Whether the agent has a session directory; false while none runs. */
    readonly available: boolean;
    readonly plan: Plan | null;
    readonly todos: readonly Todo[];
    readonly files: readonly SessionFile[];
    readonly filesTruncated: boolean;
}

/** As many calls as the server keeps in a snapshot. */
export const MAX_TOOL_CALLS = 100;

export const NO_SESSION: SessionContent = {available: false, plan: null, todos: [], files: [], filesTruncated: false};

const STATUSES: ReadonlySet<string> = new Set<ToolStatus>(['running', 'complete', 'failed']);

type Fields = Record<string, unknown>;

function fields(value: unknown, what: string): Fields {
    if (!value || typeof value !== 'object') throw new TypeError(`Malformed ${what}: ${JSON.stringify(value)}`);
    return value as Fields;
}

function optionalString(value: unknown): string | null {
    return typeof value === 'string' ? value : null;
}

export function parseToolCall(value: unknown): ToolCall {
    const v = fields(value, 'tool call');
    if (typeof v.id !== 'number' || typeof v.title !== 'string' || typeof v.tool !== 'string'
        || typeof v.status !== 'string' || !STATUSES.has(v.status) || typeof v.started !== 'number'
        || typeof v.hooks !== 'number') {
        throw new TypeError('Malformed tool call: ' + JSON.stringify(value));
    }
    return {
        id: v.id,
        title: v.title,
        tool: v.tool,
        kind: optionalString(v.kind),
        status: v.status as ToolStatus,
        started: v.started,
        durationMs: typeof v.durationMs === 'number' ? v.durationMs : null,
        hooks: v.hooks,
    };
}

export function parseToolCalls(value: unknown): ToolCall[] {
    if (!Array.isArray(value)) throw new TypeError('Malformed tool calls: ' + JSON.stringify(value));
    return value.map(parseToolCall);
}

export function parseToolCallDetail(value: unknown): ToolCallDetail {
    const v = fields(value, 'tool call');
    if (typeof v.input !== 'string' || typeof v.output !== 'string' || !Array.isArray(v.hookStages)) {
        throw new TypeError('Malformed tool call: ' + JSON.stringify(value));
    }
    const hookStages = v.hookStages.map(stage => {
        const s = fields(stage, 'hook stage');
        if (typeof s.trigger !== 'string' || typeof s.script !== 'string' || typeof s.outcome !== 'string'
            || typeof s.durationMs !== 'number') {
            throw new TypeError('Malformed hook stage: ' + JSON.stringify(stage));
        }
        return {
            trigger: s.trigger, script: s.script, outcome: s.outcome, durationMs: s.durationMs,
            detail: optionalString(s.detail),
        };
    });
    return {
        ...parseToolCall(value), input: v.input, originalInput: optionalString(v.originalInput), output: v.output,
        hookStages,
    };
}

export function parseSession(value: unknown): SessionContent {
    const v = fields(value, 'session');
    if (typeof v.available !== 'boolean' || !Array.isArray(v.todos) || !Array.isArray(v.files)
        || typeof v.filesTruncated !== 'boolean') {
        throw new TypeError('Malformed session: ' + JSON.stringify(value));
    }
    let plan: Plan | null = null;
    if (v.plan !== undefined) {
        const p = fields(v.plan, 'plan');
        if (typeof p.markdown !== 'string' || typeof p.truncated !== 'boolean' || typeof p.done !== 'number'
            || typeof p.total !== 'number') {
            throw new TypeError('Malformed plan: ' + JSON.stringify(v.plan));
        }
        plan = {markdown: p.markdown, truncated: p.truncated, done: p.done, total: p.total};
    }
    const todos = v.todos.map(todo => {
        const t = fields(todo, 'task');
        if (typeof t.id !== 'string' || typeof t.title !== 'string' || typeof t.status !== 'string') {
            throw new TypeError('Malformed task: ' + JSON.stringify(todo));
        }
        return {id: t.id, title: t.title, description: optionalString(t.description), status: t.status};
    });
    const files = v.files.map(file => {
        const f = fields(file, 'session file');
        if (typeof f.path !== 'string' || typeof f.size !== 'number' || typeof f.modified !== 'number') {
            throw new TypeError('Malformed session file: ' + JSON.stringify(file));
        }
        return {path: f.path, size: f.size, modified: f.modified};
    });
    return {available: v.available, plan, todos, files, filesTruncated: v.filesTruncated};
}

/**
 * Applies a batch of changed calls: each replaces the call with its id or is added. `replace`
 * means the list was cleared and `changed` is all of it. Keeps the newest {@link MAX_TOOL_CALLS},
 * oldest first.
 */
export function mergeToolCalls(current: readonly ToolCall[], changed: readonly ToolCall[],
                               replace: boolean): ToolCall[] {
    const byId = new Map<number, ToolCall>(replace ? [] : current.map(call => [call.id, call]));
    for (const call of changed) byId.set(call.id, call);
    return [...byId.values()].sort((a, b) => a.id - b.id).slice(-MAX_TOOL_CALLS);
}

const TODO_LABELS: Readonly<Record<string, string>> = {
    pending: 'To do',
    in_progress: 'In progress',
    blocked: 'Blocked',
    done: 'Done',
};

export function todoLabel(status: string): string {
    return TODO_LABELS[status] ?? status;
}

/** "3 of 7 done", or nothing for a plan without task items. */
export function planProgress(plan: Plan): string {
    return plan.total > 0 ? `${plan.done} of ${plan.total} done` : '';
}

export function formatSize(bytes: number): string {
    if (bytes < 0) return '';
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(bytes < 10 * 1024 ? 1 : 0)} KB`;
    return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}
