/** Reading the web UI's JSON API. */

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
