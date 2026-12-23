/**
 * The browser's copy of the server state, kept current from the typed event stream
 * (`GET /api/v1/state` for the snapshot, `GET /api/v1/events` for what follows it).
 */

export interface AppState {
    readonly project: string;
    readonly version: string;
    /** Whether an agent is connected in the IDE. */
    readonly connected: boolean;
    /** Whether the agent is working on a turn. */
    readonly running: boolean;
}

/** The link to the IDE, not the agent: `live` means events are arriving. */
export type LinkStatus = 'connecting' | 'live' | 'offline';

export interface StoreSnapshot {
    readonly state: AppState | null;
    readonly link: LinkStatus;
}

export type StoreListener = (snapshot: StoreSnapshot) => void;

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

export function parseState(value: unknown): AppState {
    const v = value as Partial<Record<keyof AppState, unknown>> | null;
    if (!v || typeof v.project !== 'string' || typeof v.version !== 'string'
        || typeof v.connected !== 'boolean' || typeof v.running !== 'boolean') {
        throw new Error('Malformed app state: ' + JSON.stringify(value));
    }
    return {project: v.project, version: v.version, connected: v.connected, running: v.running};
}

export class AppStore {
    private snapshot: StoreSnapshot = {state: null, link: 'connecting'};
    private readonly listeners = new Set<StoreListener>();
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
    }

    private update(change: Partial<StoreSnapshot>): void {
        this.snapshot = {...this.snapshot, ...change};
        for (const listener of this.listeners) listener(this.snapshot);
    }
}
