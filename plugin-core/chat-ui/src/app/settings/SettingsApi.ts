/**
 * Reads and picks the connected agent's session options. They change only when the user picks one
 * or the agent or its model changes, so the view asks for them then rather than listening.
 */
import {OPTIONS_URL, parseOptions, type SessionOption} from './model';

export interface SettingsApiDeps {
    fetch: (url: string, init?: RequestInit) => Promise<Response>;
    /** Called when the server no longer recognises this device. */
    onUnauthorized: () => void;
}

export class SettingsApi {
    constructor(private readonly deps: SettingsApiDeps) {
    }

    /** The options with the value in effect; none while no agent is connected. */
    async options(): Promise<SessionOption[]> {
        return parseOptions(await this.read(await this.deps.fetch(OPTIONS_URL)));
    }

    /** Picks a value; resolves to the options as they are afterwards. */
    async select(key: string, value: string): Promise<SessionOption[]> {
        const response = await this.deps.fetch(OPTIONS_URL, {
            method: 'POST',
            headers: {'Content-Type': 'application/json'},
            body: JSON.stringify({key, value}),
        });
        return parseOptions(await this.read(response));
    }

    private async read(response: Response): Promise<unknown> {
        if (response.status === 401) {
            this.deps.onUnauthorized();
            throw new Error('This device is no longer paired');
        }
        if (!response.ok) throw new Error(`${OPTIONS_URL} failed: HTTP ${response.status}`);
        return await response.json();
    }
}
