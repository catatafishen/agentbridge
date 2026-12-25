/**
 * Keeps the list of changed files current: loads `GET /api/v1/review`, then takes each `review`
 * event that is newer than what it holds. Every event carries the whole list, so a newer one
 * simply replaces it.
 */
import {getJson} from '../http';
import type {AppStore} from '../store';
import {EMPTY_REVIEW, type FileDiff, parseDiff, parseReview, type Review} from './model';

export const REVIEW_EVENT = 'review';

export type ReviewListener = (review: Review, loaded: boolean) => void;

export interface ReviewStoreDeps {
    fetch: (url: string) => Promise<Response>;
    events: Pick<AppStore, 'on' | 'onSync'>;
    onUnauthorized: () => void;
}

export class ReviewStore {
    private review: Review = EMPTY_REVIEW;
    private loaded = false;
    /** Stream position of what is held; anything at or before it is older. */
    private seq = -1;
    private loadId = 0;
    private readonly listeners = new Set<ReviewListener>();

    constructor(private readonly deps: ReviewStoreDeps) {
        deps.events.on(REVIEW_EVENT, (data, seq) => this.receive(data, seq));
        deps.events.onSync(() => void this.load());
    }

    get(): Review {
        return this.review;
    }

    subscribe(listener: ReviewListener): () => void {
        this.listeners.add(listener);
        listener(this.review, this.loaded);
        return () => this.listeners.delete(listener);
    }

    /** Loads the list. A newer call supersedes one in flight, and a newer event beats either. */
    async load(): Promise<void> {
        const id = ++this.loadId;
        try {
            const body = await getJson(this.deps, '/api/v1/review');
            if (id !== this.loadId || body === null) return;
            if (typeof body.seq !== 'number') throw new Error('Review response has no stream position');
            const review = parseReview(body);
            if (body.seq < this.seq) return;
            this.replace(review, body.seq);
        } catch (error) {
            // The app store retries the connection and then asks again; until then what is shown stays.
            if (id === this.loadId) console.error('[AgentBridge] could not load the changed files', error);
        }
    }

    /**
     * The diff of one changed file, or null when the agent's changes no longer include it.
     * `whole` asks for every line of the file, the changes marked in their places.
     */
    async diff(path: string, whole = false): Promise<FileDiff | null> {
        const query = '/api/v1/review/diff?path=' + encodeURIComponent(path) + (whole ? '&context=all' : '');
        const body = await getJson(this.deps, query);
        return body === null ? null : parseDiff(body);
    }

    private receive(data: unknown, seq: number): void {
        if (seq <= this.seq) return;
        try {
            this.replace(parseReview(data), seq);
        } catch (error) {
            console.error('[AgentBridge] review event could not be read; reloading', error);
            void this.load();
        }
    }

    private replace(review: Review, seq: number): void {
        this.review = review;
        this.seq = seq;
        this.loaded = true;
        for (const listener of this.listeners) listener(this.review, this.loaded);
    }
}
