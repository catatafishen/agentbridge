/** Reading the web UI's JSON API. */

/** A request the server refused. `reason` is the server's own explanation, when it sent one. */
export class HttpError extends Error {
    constructor(url: string, readonly status: number, readonly reason: string | null) {
        super(`${url} failed: HTTP ${status}` + (reason ? `: ${reason}` : ''));
        this.name = 'HttpError';
    }

    /** The error for `response`, with the `error` field of its JSON body as the reason. */
    static async of(url: string, response: Response): Promise<HttpError> {
        let reason: string | null = null;
        try {
            const body: unknown = await response.json();
            const error = (body as Record<string, unknown> | null)?.error;
            if (typeof error === 'string') reason = error;
        } catch {
            // No JSON body: the status is all there is to say.
        }
        return new HttpError(url, response.status, reason);
    }
}

export interface GetJsonDeps {
    fetch: (url: string) => Promise<Response>;
    /** Called when the server no longer recognises this device. */
    onUnauthorized: () => void;
}

/**
 * Fetches a JSON object. Resolves to null when there is no such thing (404) or the device is no
 * longer paired (401, after `onUnauthorized`); rejects on any other failure.
 */
export async function getJson(deps: GetJsonDeps, url: string): Promise<Record<string, unknown> | null> {
    const response = await deps.fetch(url);
    if (response.status === 401) {
        deps.onUnauthorized();
        return null;
    }
    if (response.status === 404) return null;
    if (!response.ok) throw new Error(`${url} failed: HTTP ${response.status}`);
    return await response.json();
}
