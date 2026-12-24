/**
 * The browser's copy of the server state, kept current from the typed event stream
 * (`GET /api/v1/state` for the snapshot, `GET /api/v1/events` for what follows it).
 */

/** Something the user can pick by id: a model, or an agent to connect to. */
export interface Choice {
    readonly id: string;
    readonly name: string;
}

export interface AppState {
    readonly project: string;
    readonly version: string;
    /** Whether an agent is connected in the IDE. */
    readonly connected: boolean;
    /** The connected agent's name, as the agents to connect list it; empty while none is connected. */
    readonly agent: string;
    /** Whether the agent is working on a turn. */
    readonly running: boolean;
    /** Id of the model the agent runs; empty when unknown. */
    readonly model: string;
    readonly models: readonly Choice[];
    /** The agents that can be connected. */
    readonly profiles: readonly Choice[];
    /** How full the chat's context window is; null until the agent reports it. */
    readonly context: ContextUsage | null;
}

/** Tokens in the agent's context window: `used` of `size`, which is positive. */
export interface ContextUsage {
    readonly used: number;
    readonly size: number;
}

/** The link to the IDE, not the agent: `live` means events are arriving. */
export type LinkStatus = 'connecting' | 'live' | 'offline';

export interface StoreSnapshot {
    readonly state: AppState | null;
    readonly link: LinkStatus;
}

export type StoreListener = (snapshot: StoreSnapshot) => void;

/** Receives one event of the stream: its payload and its position. */
export type StreamListener = (data: unknown, seq: number) => void;

/** The parts of `EventSource` the store uses, so tests can supply a fake. */
export interface EventSourceLike {
    addEventListener(type: string, listener: (event: MessageEvent) => void): void;

    readonly readyState: number;
    onopen: ((event: Event) => void) | null;
    onerror: ((event: Event) => void) | null;

    close(): void;
}

export interface StoreDeps {
    fetch: (url: string) => Promise<Response>;
    openEvents: (url: string) => EventSourceLike;
    /** Called when the server no longer recognises this device. */
    onUnauthorized: () => void;
}

/** `EventSource.CLOSED`: the browser has stopped trying to reconnect. */
const EVENT_SOURCE_CLOSED = 2;
const RETRY_DELAY_MS = 5000;

function parseChoices(value: unknown, what: string): Choice[] {
    if (!Array.isArray(value)) throw new Error(`Malformed app state: ${what} is not a list`);
    return value.map(item => {
        if (!item || typeof item.id !== 'string' || typeof item.name !== 'string') {
            throw new Error(`Malformed app state: bad entry in ${what}: ${JSON.stringify(item)}`);
        }
        return {id: item.id, name: item.name};
    });
}

function parseContext(value: unknown): ContextUsage | null {
    if (value === null) return null;
    const v = value as Partial<ContextUsage> | undefined;
    if (!v || typeof v.used !== 'number' || typeof v.size !== 'number' || v.used < 0 || v.size <= 0) {
        throw new Error('Malformed app state: bad context ' + JSON.stringify(value));
    }
    return {used: v.used, size: v.size};
}

export function parseState(value: unknown): AppState {
    const v = value as Partial<Record<keyof AppState, unknown>> | null;
    if (!v || typeof v.project !== 'string' || typeof v.version !== 'string'
        || typeof v.connected !== 'boolean' || typeof v.agent !== 'string' || typeof v.running !== 'boolean'
        || typeof v.model !== 'string') {
        throw new Error('Malformed app state: ' + JSON.stringify(value));
    }
    return {
        project: v.project,
        version: v.version,
        connected: v.connected,
        agent: v.agent,
        running: v.running,
        model: v.model,
        models: parseChoices(v.models, 'models'),
        profiles: parseChoices(v.profiles, 'profiles'),
        context: parseContext(v.context),
    };
}

export class AppStore {
    private snapshot: StoreSnapshot = {state: null, link: 'connecting'};
    private readonly listeners = new Set<StoreListener>();
    private readonly eventListeners = new Map<string, Set<StreamListener>>();
    private readonly syncListeners = new Set<() => void>();
    private events: EventSourceLike | null = null;

    constructor(private readonly deps: StoreDeps) {
    }

    get(): StoreSnapshot {
        return this.snapshot;
    }

    subscribe(listener: StoreListener): () => void {
        this.listeners.add(listener);
        listener(this.snapshot);
        return () => this.listeners.delete(listener);
    }

    /** Listens for stream events of one type, across reconnects. */
    on(type: string, listener: StreamListener): () => void {
        let listeners = this.eventListeners.get(type);
        if (!listeners) {
            listeners = new Set();
            this.eventListeners.set(type, listeners);
            if (this.events) this.forward(this.events, type);
        }
        listeners.add(listener);
        return () => listeners.delete(listener);
    }

    /**
     * Calls `listener` each time the stream is (re)started from a snapshot. Events in between may
     * have been missed, so whoever keeps state built from events reloads it then.
     */
    onSync(listener: () => void): () => void {
        this.syncListeners.add(listener);
        return () => this.syncListeners.delete(listener);
    }

    /** Loads the snapshot, then follows the event stream from the position it was taken at. */
    async connect(): Promise<void> {
        this.events?.close();
        this.events = null;
        let seq: number;
        try {
            const response = await this.deps.fetch('/api/v1/state');
            if (response.status === 401) {
                this.deps.onUnauthorized();
                return;
            }
            if (!response.ok) throw new Error('State request failed: HTTP ' + response.status);
            const body = await response.json();
            if (typeof body.seq !== 'number') throw new Error('State response has no stream position');
            seq = body.seq;
            this.update({state: parseState(body)});
        } catch (error) {
            console.error('[AgentBridge] could not load state', error);
            this.update({link: 'offline'});
            setTimeout(() => void this.connect(), RETRY_DELAY_MS);
            return;
        }
        this.follow(seq);
        for (const listener of this.syncListeners) listener();
    }

    close(): void {
        this.events?.close();
        this.events = null;
    }

    private follow(seq: number): void {
        const events = this.deps.openEvents('/api/v1/events?from=' + seq);
        this.events = events;
        events.onopen = () => this.update({link: 'live'});
        events.onerror = () => {
            this.update({link: 'offline'});
            // EventSource reconnects by itself and resumes from the last event id it saw, unless
            // the server refused the stream outright (e.g. this device was unpaired). Then it
            // gives up, and reloading the snapshot finds out why.
            if (events.readyState === EVENT_SOURCE_CLOSED && this.events === events) {
                this.events = null;
                setTimeout(() => void this.connect(), RETRY_DELAY_MS);
            }
        };
        events.addEventListener('state', event => {
            this.update({state: parseState(JSON.parse(event.data)), link: 'live'});
        });
        // The server no longer retains the events after our position: start over from a snapshot.
        events.addEventListener('reset', () => void this.connect());
        for (const type of this.eventListeners.keys()) this.forward(events, type);
    }

    private forward(events: EventSourceLike, type: string): void {
        events.addEventListener(type, event => {
            const data: unknown = JSON.parse(event.data);
            const seq = Number(event.lastEventId);
            for (const listener of this.eventListeners.get(type) ?? []) listener(data, seq);
        });
    }

    private update(change: Partial<StoreSnapshot>): void {
        this.snapshot = {...this.snapshot, ...change};
        for (const listener of this.listeners) listener(this.snapshot);
    }
}
