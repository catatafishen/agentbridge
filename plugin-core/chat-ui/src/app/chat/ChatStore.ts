/**
 * Keeps the conversation current: loads `GET /api/v1/chat`, then applies the chat events of the
 * stream that are newer than that snapshot.
 */
import type {AppStore} from '../store';
import {applyChatEvent, CHAT_EVENTS, CHAT_RESET_EVENT, type ChatState, EMPTY_CHAT, parseSnapshot} from './model';

export type ChatListener = (chat: ChatState, loaded: boolean) => void;

interface StreamEvent {
    readonly type: string;
    readonly data: unknown;
    readonly seq: number;
}

export interface ChatStoreDeps {
    fetch: (url: string) => Promise<Response>;
    /** The stream to take events from. */
    events: Pick<AppStore, 'on' | 'onSync'>;
    onUnauthorized: () => void;
}

export class ChatStore {
    private chat: ChatState = EMPTY_CHAT;
    private loaded = false;
    /** Position of the snapshot held; events at or before it are already part of it. */
    private seq = 0;
    /** Events that arrived while a snapshot was being loaded. */
    private waiting: StreamEvent[] | null = null;
    private loadId = 0;
    private readonly listeners = new Set<ChatListener>();

    constructor(private readonly deps: ChatStoreDeps) {
        for (const type of CHAT_EVENTS) {
            deps.events.on(type, (data, seq) => this.receive({type, data, seq}));
        }
        deps.events.on(CHAT_RESET_EVENT, () => void this.load());
        deps.events.onSync(() => void this.load());
    }

    get(): ChatState {
        return this.chat;
    }

    subscribe(listener: ChatListener): () => void {
        this.listeners.add(listener);
        listener(this.chat, this.loaded);
        return () => this.listeners.delete(listener);
    }

    /** Replaces the conversation with a new snapshot. A newer call supersedes one in flight. */
    async load(): Promise<void> {
        const id = ++this.loadId;
        this.waiting = [];
        try {
            const response = await this.deps.fetch('/api/v1/chat');
            if (id !== this.loadId) return;
            if (response.status === 401) {
                this.deps.onUnauthorized();
                return;
            }
            if (!response.ok) throw new Error('Chat request failed: HTTP ' + response.status);
            const snapshot = parseSnapshot(await response.json());
            if (id !== this.loadId) return;
            const waiting = this.waiting ?? [];
            this.waiting = null;
            this.chat = snapshot.chat;
            this.seq = snapshot.seq;
            this.loaded = true;
            for (const event of waiting) this.apply(event);
            this.notify();
        } catch (error) {
            if (id !== this.loadId) return;
            // The app store retries the connection and then asks for a new snapshot; until then
            // what is on screen stays.
            console.error('[AgentBridge] could not load the conversation', error);
            this.waiting = null;
        }
    }

    private receive(event: StreamEvent): void {
        if (this.waiting) {
            this.waiting.push(event);
            return;
        }
        if (this.apply(event)) this.notify();
    }

    /** @returns whether the conversation changed */
    private apply(event: StreamEvent): boolean {
        if (event.seq <= this.seq) return false;
        try {
            this.chat = applyChatEvent(this.chat, event.type, event.data);
            this.seq = event.seq;
            return true;
        } catch (error) {
            console.error('[AgentBridge] chat event could not be applied; reloading', error);
            void this.load();
            return false;
        }
    }

    private notify(): void {
        for (const listener of this.listeners) listener(this.chat, this.loaded);
    }
}
