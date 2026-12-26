/**
 * The server side of push notifications: its key, and the subscriptions it sends to.
 */

export const PUSH_URL = '/api/v1/push';

export interface PushApiDeps {
    fetch: (url: string, init?: RequestInit) => Promise<Response>;
    /** Called when the server no longer recognises this device. */
    onUnauthorized: () => void;
}

export class PushApi {
    constructor(private readonly deps: PushApiDeps) {
    }

    /** The server's VAPID public key, base64url-encoded, to subscribe with. */
    async publicKey(): Promise<string> {
        const response = this.check(await this.deps.fetch(PUSH_URL), PUSH_URL);
        const body = await response.json() as { publicKey?: unknown };
        if (typeof body.publicKey !== 'string' || !body.publicKey) {
            throw new Error(`${PUSH_URL} answered without a publicKey`);
        }
        return body.publicKey;
    }

    /** Hands the browser's subscription to the server, which sends to it from then on. */
    async subscribe(subscription: PushSubscriptionJSON): Promise<void> {
        await this.post(PUSH_URL + '/subscribe', subscription);
    }

    async unsubscribe(endpoint: string): Promise<void> {
        await this.post(PUSH_URL + '/unsubscribe', {endpoint});
    }

    private async post(url: string, body: unknown): Promise<void> {
        this.check(await this.deps.fetch(url, {
            method: 'POST',
            headers: {'Content-Type': 'application/json'},
            body: JSON.stringify(body),
        }), url);
    }

    /** The response if it succeeded; otherwise throws, after handing a lost pairing to the app. */
    private check(response: Response, url: string): Response {
        if (response.status === 401) {
            this.deps.onUnauthorized();
            throw new Error('This device is no longer paired');
        }
        if (!response.ok) throw new Error(`${url} failed: HTTP ${response.status}`);
        return response;
    }
}
