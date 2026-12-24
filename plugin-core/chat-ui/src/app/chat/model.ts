/**
 * The conversation as the browser holds it, and how the events of the stream change it.
 * Mirrors `WebChatSerializer.java` and `WebChatFeed.java`; everything here is pure.
 */

export interface FileRef {
    readonly name: string;
    readonly path: string;
}

/**
 * One item of the transcript. `type` decides which of the optional fields are present; an entry
 * the server sends with a type this client does not know is kept and drawn as nothing.
 */
export interface ChatEntry {
    readonly id: string;
    readonly type: string;
    /** ISO 8601, or empty. */
    readonly ts: string;
    /** prompt, text, thinking, nudge */
    readonly text?: string;
    /** prompt, files */
    readonly files?: readonly FileRef[];
    /** tool */
    readonly title?: string;
    readonly kind?: string;
    /** tool, subagent: pending, running, complete, failed, denied */
    readonly status?: string | null;
    readonly description?: string | null;
    readonly arguments?: string | null;
    readonly argumentsTruncated?: boolean;
    readonly result?: string | null;
    readonly resultTruncated?: boolean;
    readonly denied?: boolean;
    readonly denialReason?: string | null;
    /** tool: the plugin's tool that ran the call, or null when the agent ran it itself */
    readonly tool?: string | null;
    /** subagent */
    readonly agentType?: string;
    readonly prompt?: string | null;
    readonly promptTruncated?: boolean;
    /** subagent: its own text, thinking and tool calls, once it has finished */
    readonly children?: readonly ChatEntry[];
    /** subagent: whether older children were left out */
    readonly childrenTruncated?: boolean;
    /** stats */
    readonly durationMs?: number;
    readonly inputTokens?: number;
    readonly outputTokens?: number;
    readonly costUsd?: number;
    readonly toolCalls?: number;
    readonly linesAdded?: number;
    readonly linesRemoved?: number;
    readonly model?: string;
    /** status */
    readonly icon?: string;
    readonly message?: string;
    /** separator */
    readonly agent?: string;
    /** nudge: human, or a kind of automatic correction */
    readonly source?: string;
    /** notice: error or info */
    readonly level?: string;
}

export interface PermissionRequest {
    readonly reqId: string;
    readonly tool: string;
    readonly description: string;
}

export interface QuestionOption {
    readonly label: string;
    readonly text: string;
}

/** A question button that runs an IDE tool and answers with its result. */
export interface QuestionAction {
    readonly label: string;
    /** The IDE tool it runs. */
    readonly tool: string;
    /** default, primary, success, warning or danger */
    readonly style: string;
}

export interface Question {
    readonly reqId: string;
    readonly question: string;
    readonly options: readonly QuestionOption[];
    /** Referred to by position when one is pressed. */
    readonly actions: readonly QuestionAction[];
    /** Epoch milliseconds after which the agent stops waiting. */
    readonly deadline: number;
}

export interface QueuedNudge {
    readonly id: string;
    readonly text: string;
}

/** A message that is sent when the current turn ends. */
export interface QueuedMessage {
    readonly id: string;
    readonly text: string;
    /** Shown above it, such as the countdown of a scheduled send. */
    readonly caption?: string;
}

/** Everything that waits for the user, or for the turn to end. */
export interface Pending {
    readonly permissions: readonly PermissionRequest[];
    readonly question: Question | null;
    readonly nudges: readonly QueuedNudge[];
    readonly queued: readonly QueuedMessage[];
}

export interface ChatState {
    readonly entries: readonly ChatEntry[];
    /** Whether older entries exist that the snapshot left out. */
    readonly truncated: boolean;
    readonly pending: Pending;
}

export const NO_PENDING: Pending = {permissions: [], question: null, nudges: [], queued: []};
export const EMPTY_CHAT: ChatState = {entries: [], truncated: false, pending: NO_PENDING};

/** The stream events that change the chat. */
export const CHAT_EVENTS = ['chat.entry', 'chat.delta', 'chat.remove', 'chat.pending', 'chat.notice'] as const;
/** Tells the client that the transcript changed wholesale and must be loaded again. */
export const CHAT_RESET_EVENT = 'chat.reset';

function fail(what: string, value: unknown): never {
    throw new Error(`Malformed ${what}: ${JSON.stringify(value)}`);
}

export function parseEntry(value: unknown): ChatEntry {
    const v = value as Partial<ChatEntry> | null;
    if (!v || typeof v.id !== 'string' || typeof v.type !== 'string') fail('chat entry', value);
    return {...v, id: v.id, type: v.type, ts: typeof v.ts === 'string' ? v.ts : ''};
}

export function parsePending(value: unknown): Pending {
    const v = value as Partial<Pending> | null;
    if (!v || !Array.isArray(v.permissions) || !Array.isArray(v.nudges) || !Array.isArray(v.queued)
        || v.question === undefined) {
        fail('pending state', value);
    }
    const question = v.question;
    if (question !== null && (!Array.isArray(question.options) || !Array.isArray(question.actions))) {
        fail('question', question);
    }
    return {permissions: v.permissions, question, nudges: v.nudges, queued: v.queued};
}

export function parseSnapshot(value: unknown): { chat: ChatState; seq: number } {
    const v = value as { entries?: unknown; truncated?: unknown; pending?: unknown; seq?: unknown } | null;
    if (!v || !Array.isArray(v.entries) || typeof v.seq !== 'number') fail('chat snapshot', value);
    return {
        chat: {
            entries: v.entries.map(parseEntry),
            truncated: v.truncated === true,
            pending: parsePending(v.pending),
        },
        seq: v.seq,
    };
}

function upsert(entries: readonly ChatEntry[], entry: ChatEntry): ChatEntry[] {
    const index = entries.findIndex(e => e.id === entry.id);
    if (index < 0) return [...entries, entry];
    const next = entries.slice();
    next[index] = entry;
    return next;
}

interface Delta {
    readonly id: string;
    readonly type: string;
    /** Where in the entry's text this part starts. */
    readonly offset: number;
    readonly text: string;
}

/**
 * Appends streamed text. A part can overlap what the snapshot already held (the snapshot is
 * taken while text keeps arriving), so it is written at its offset rather than appended blindly.
 *
 * @throws when the part starts beyond the text held, which means a part was missed
 */
function applyDelta(entries: readonly ChatEntry[], delta: Delta): ChatEntry[] {
    const existing = entries.find(e => e.id === delta.id);
    const held = existing?.text ?? '';
    if (delta.offset > held.length) {
        throw new Error(`Streamed text for ${delta.id} starts at ${delta.offset} but only ${held.length} is held`);
    }
    const merged = held.slice(0, delta.offset) + delta.text;
    // Text the snapshot held beyond this part stays; the parts that follow will cover it.
    const text = merged.length >= held.length ? merged : merged + held.slice(merged.length);
    return upsert(entries, existing ? {...existing, text} : {id: delta.id, type: delta.type, ts: '', text});
}

let noticeCounter = 0;

/**
 * The chat after one stream event.
 *
 * @throws on a payload that is not what the server documents, or a gap in streamed text; the
 *         caller reloads the snapshot
 */
export function applyChatEvent(chat: ChatState, type: string, data: unknown): ChatState {
    switch (type) {
        case 'chat.entry':
            return {...chat, entries: upsert(chat.entries, parseEntry(data))};
        case 'chat.delta': {
            const delta = data as Partial<Delta> | null;
            if (!delta || typeof delta.id !== 'string' || typeof delta.type !== 'string'
                || typeof delta.offset !== 'number' || typeof delta.text !== 'string') {
                fail('chat delta', data);
            }
            return {...chat, entries: applyDelta(chat.entries, delta as Delta)};
        }
        case 'chat.remove': {
            const id = (data as { id?: unknown } | null)?.id;
            if (typeof id !== 'string') fail('chat removal', data);
            return {...chat, entries: chat.entries.filter(e => e.id !== id)};
        }
        case 'chat.pending':
            return {...chat, pending: parsePending(data)};
        case 'chat.notice': {
            const notice = data as { level?: unknown; message?: unknown } | null;
            if (!notice || typeof notice.level !== 'string' || typeof notice.message !== 'string') {
                fail('chat notice', data);
            }
            // Notices are not part of the saved conversation, so they have no id of their own.
            const entry: ChatEntry = {
                id: 'notice-' + ++noticeCounter, type: 'notice', ts: '',
                level: notice.level, message: notice.message,
            };
            return {...chat, entries: [...chat.entries, entry]};
        }
        default:
            throw new Error('Not a chat event: ' + type);
    }
}
