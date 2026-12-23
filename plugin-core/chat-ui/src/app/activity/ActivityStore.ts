/**
 * Keeps the agent's recent tool calls current (`GET /api/v1/activity`, then `activity.tools`
 * events that carry only the calls that changed), and loads its session directory on request.
 * Nothing announces changes to the session directory, so the view asks again when it opens,
 * after each turn, and when the user refreshes.
 */
import {getJson} from '../http';
import type {AppStore} from '../store';
import {
    mergeToolCalls,
    NO_SESSION,
    parseSession,
    parseToolCallDetail,
    parseToolCalls,
    type SessionContent,
    type ToolCall,
    type ToolCallDetail,
} from './model';

export const TOOLS_EVENT = 'activity.tools';

export type ToolsListener = (calls: readonly ToolCall[], loaded: boolean) => void;
export type SessionListener = (session: SessionContent, loadedAt: Date | null) => void;

export interface ActivityStoreDeps {
    fetch: (url: string) => Promise<Response>;
    events: Pick<AppStore, 'on' | 'onSync'>;
    onUnauthorized: () => void;
}

interface ToolsEvent {
    readonly data: unknown;
    readonly seq: number;
}

export class ActivityStore {
    private calls: readonly ToolCall[] = [];
    private loaded = false;
    private seq = -1;
    /** Events that arrived while a snapshot was loading; applied on top of it. */
    private waiting: ToolsEvent[] | null = null;
    private loadId = 0;
    private session: SessionContent = NO_SESSION;
    private sessionLoadedAt: Date | null = null;
    private sessionLoadId = 0;
    private readonly toolListeners = new Set<ToolsListener>();
    private readonly sessionListeners = new Set<SessionListener>();

    constructor(private readonly deps: ActivityStoreDeps) {
        deps.events.on(TOOLS_EVENT, (data, seq) => this.receive({data, seq}));
        deps.events.onSync(() => void this.load());
    }

    getToolCalls(): readonly ToolCall[] {
        return this.calls;
    }

    subscribeToolCalls(listener: ToolsListener): () => void {
        this.toolListeners.add(listener);
        listener(this.calls, this.loaded);
        return () => this.toolListeners.delete(listener);
    }

    subscribeSession(listener: SessionListener): () => void {
        this.sessionListeners.add(listener);
        listener(this.session, this.sessionLoadedAt);
        return () => this.sessionListeners.delete(listener);
    }

    /** Loads the tool calls. A newer call supersedes one in flight. */
    async load(): Promise<void> {
        const id = ++this.loadId;
        this.waiting = [];
        try {
            const body = await getJson(this.deps, '/api/v1/activity');
            if (id !== this.loadId || body === null) return;
            if (typeof body.seq !== 'number') throw new TypeError('Activity response has no stream position');
            const calls = parseToolCalls(body.tools);
            const waiting = this.waiting ?? [];
            this.waiting = null;
            this.calls = calls;
            this.seq = body.seq;
            this.loaded = true;
            for (const event of waiting) this.apply(event);
            this.notifyTools();
        } catch (error) {
            if (id !== this.loadId) return;
            this.waiting = null;
            // The app store retries the connection and then asks again; until then what is shown stays.
            console.error('[AgentBridge] could not load the tool calls', error);
        }
    }

    /** Reads the agent's session directory again. Failures reject, for the view to report. */
    async loadSession(): Promise<void> {
        const id = ++this.sessionLoadId;
        const body = await getJson(this.deps, '/api/v1/activity/session');
        if (id !== this.sessionLoadId || body === null) return;
        this.session = parseSession(body);
        this.sessionLoadedAt = new Date();
        for (const listener of this.sessionListeners) listener(this.session, this.sessionLoadedAt);
    }

    /** One call with its input and output, or null when it is no longer among the recent ones. */
    async toolCall(id: number): Promise<ToolCallDetail | null> {
        const body = await getJson(this.deps, '/api/v1/activity/tool?id=' + id);
        return body === null ? null : parseToolCallDetail(body);
    }

    private receive(event: ToolsEvent): void {
        if (this.waiting) {
            this.waiting.push(event);
            return;
        }
        if (this.apply(event)) this.notifyTools();
    }

    /** @returns whether the list changed */
    private apply(event: ToolsEvent): boolean {
        if (event.seq <= this.seq) return false;
        try {
            const data = event.data as { tools?: unknown; replace?: unknown } | null;
            if (!data || typeof data.replace !== 'boolean') throw new TypeError('Malformed tool call event');
            this.calls = mergeToolCalls(this.calls, parseToolCalls(data.tools), data.replace);
            this.seq = event.seq;
            return true;
        } catch (error) {
            console.error('[AgentBridge] tool call event could not be read; reloading', error);
            void this.load();
            return false;
        }
    }

    private notifyTools(): void {
        for (const listener of this.toolListeners) listener(this.calls, this.loaded);
    }
}
