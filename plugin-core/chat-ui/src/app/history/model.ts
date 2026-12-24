/**
 * Earlier sessions, as `GET /api/v1/history` (a page of sessions), `/history/session` (one
 * session's turns) and `/history/turn` (one turn's transcript) send them.
 */
import {type ChatEntry, parseEntry} from '../chat/model';

export interface CommitRef {
    readonly hash: string;
    readonly message: string | null;
}

export interface SessionSummary {
    readonly id: string;
    /** The session's name, else its first prompt, else its agent. */
    readonly label: string;
    readonly agent: string;
    /** The first prompt that matched the search, when searching. */
    readonly matchedPrompt: string | null;
    /** Epoch milliseconds. */
    readonly started: number;
    readonly lastActivity: number;
    readonly turns: number;
    readonly linesAdded: number;
    readonly linesRemoved: number;
    readonly branches: readonly string[];
    /** The newest few; {@link commitCount} says how many there are. */
    readonly commits: readonly CommitRef[];
    readonly commitCount: number;
    /** Whether the chat continues this session. */
    readonly current: boolean;
}

export interface SessionPage {
    readonly sessions: readonly SessionSummary[];
    readonly hasMore: boolean;
    /** Every branch a session touched, most recently used first. */
    readonly branches: readonly string[];
}

export interface Turn {
    readonly id: string;
    readonly prompt: string;
    readonly started: number;
    readonly branch: string | null;
    readonly commits: readonly CommitRef[];
    readonly linesAdded: number;
    readonly linesRemoved: number;
}

export interface SessionDetail {
    readonly id: string;
    readonly label: string;
    readonly agent: string;
    readonly started: number;
    readonly lastActivity: number;
    readonly current: boolean;
    readonly turns: readonly Turn[];
}

export interface TurnTranscript {
    readonly entries: readonly ChatEntry[];
    /** Whether the turn has more entries than were sent. */
    readonly truncated: boolean;
}

export interface SessionQuery {
    readonly text: string;
    /** '' for every branch. */
    readonly branch: string;
}

export const HISTORY_PATH = '/history';

type Fields = Record<string, unknown>;

function fields(value: unknown, what: string): Fields {
    if (!value || typeof value !== 'object') throw new TypeError(`Malformed ${what}: ${JSON.stringify(value)}`);
    return value as Fields;
}

function isNumber(value: unknown): value is number {
    return typeof value === 'number';
}

function strings(value: unknown, what: string): string[] {
    if (!Array.isArray(value) || !value.every(item => typeof item === 'string')) {
        throw new TypeError(`Malformed ${what}: ${JSON.stringify(value)}`);
    }
    return value;
}

function commits(value: unknown): CommitRef[] {
    if (!Array.isArray(value)) throw new TypeError('Malformed commits: ' + JSON.stringify(value));
    return value.map(commit => {
        const c = fields(commit, 'commit');
        if (typeof c.hash !== 'string') throw new TypeError('Malformed commit: ' + JSON.stringify(commit));
        return {hash: c.hash, message: typeof c.message === 'string' ? c.message : null};
    });
}

export function parseSessionSummary(value: unknown): SessionSummary {
    const v = fields(value, 'session');
    if (typeof v.id !== 'string' || typeof v.label !== 'string' || typeof v.agent !== 'string'
        || !isNumber(v.started) || !isNumber(v.lastActivity) || !isNumber(v.turns) || !isNumber(v.linesAdded)
        || !isNumber(v.linesRemoved) || !isNumber(v.commitCount) || typeof v.current !== 'boolean') {
        throw new TypeError('Malformed session: ' + JSON.stringify(value));
    }
    return {
        id: v.id, label: v.label, agent: v.agent,
        matchedPrompt: typeof v.matchedPrompt === 'string' ? v.matchedPrompt : null,
        started: v.started, lastActivity: v.lastActivity, turns: v.turns,
        linesAdded: v.linesAdded, linesRemoved: v.linesRemoved,
        branches: strings(v.branches, 'branches'), commits: commits(v.commits), commitCount: v.commitCount,
        current: v.current,
    };
}

export function parseSessionPage(value: unknown): SessionPage {
    const v = fields(value, 'session list');
    if (!Array.isArray(v.sessions) || typeof v.hasMore !== 'boolean') {
        throw new TypeError('Malformed session list: ' + JSON.stringify(value));
    }
    return {
        sessions: v.sessions.map(parseSessionSummary), hasMore: v.hasMore,
        branches: strings(v.branches, 'branches'),
    };
}

function parseTurn(value: unknown): Turn {
    const v = fields(value, 'turn');
    if (typeof v.id !== 'string' || typeof v.prompt !== 'string' || !isNumber(v.started)
        || !isNumber(v.linesAdded) || !isNumber(v.linesRemoved)) {
        throw new TypeError('Malformed turn: ' + JSON.stringify(value));
    }
    return {
        id: v.id, prompt: v.prompt, started: v.started, branch: typeof v.branch === 'string' ? v.branch : null,
        commits: commits(v.commits), linesAdded: v.linesAdded, linesRemoved: v.linesRemoved,
    };
}

export function parseSessionDetail(value: unknown): SessionDetail {
    const v = fields(value, 'session');
    if (typeof v.id !== 'string' || typeof v.label !== 'string' || typeof v.agent !== 'string'
        || !isNumber(v.started) || !isNumber(v.lastActivity) || typeof v.current !== 'boolean'
        || !Array.isArray(v.turns)) {
        throw new TypeError('Malformed session: ' + JSON.stringify(value));
    }
    return {
        id: v.id, label: v.label, agent: v.agent, started: v.started, lastActivity: v.lastActivity,
        current: v.current, turns: v.turns.map(parseTurn),
    };
}

export function parseTurnTranscript(value: unknown): TurnTranscript {
    const v = fields(value, 'turn');
    if (!Array.isArray(v.entries) || typeof v.truncated !== 'boolean') {
        throw new TypeError('Malformed turn: ' + JSON.stringify(value));
    }
    return {entries: v.entries.map(parseEntry), truncated: v.truncated};
}

/** The app path of a session's page. */
export function sessionPath(id: string): string {
    return `${HISTORY_PATH}/${encodeURIComponent(id)}`;
}

/** The query string of a search; empty fields are left out. */
export function searchUrl(query: SessionQuery, offset: number): string {
    const params = new URLSearchParams();
    if (query.text.trim()) params.set('q', query.text.trim());
    if (query.branch) params.set('branch', query.branch);
    if (offset > 0) params.set('offset', String(offset));
    const search = params.toString();
    return '/api/v1/history' + (search ? '?' + search : '');
}

/** "5 Jan 2026, 09:00": a date as well as the time, since sessions span days. */
export function formatDateTime(epochMs: number): string {
    return new Date(epochMs).toLocaleString([], {dateStyle: 'medium', timeStyle: 'short'});
}

/** "3 turns · 2 commits". */
export function sessionFacts(session: Pick<SessionSummary, 'turns' | 'commitCount'>): string {
    const turns = session.turns === 1 ? '1 turn' : `${session.turns} turns`;
    if (session.commitCount === 0) return turns;
    return `${turns} · ${session.commitCount === 1 ? '1 commit' : session.commitCount + ' commits'}`;
}

/** The first seven characters, as git shows a commit. */
export function shortHash(hash: string): string {
    return hash.slice(0, 7);
}
