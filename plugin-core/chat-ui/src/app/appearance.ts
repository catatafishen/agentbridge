/**
 * The chat colours the user configured in the IDE (message bubble accents and tool kinds), so the
 * web chat looks like the IDE's. Mirrors `WebAppearanceRoutes.java`.
 *
 * Each colour is set on `<html>` as `--ide-light-<role>` and `--ide-dark-<role>`; tokens.css picks
 * the one of the web UI's own theme and falls back to the IDE's defaults until they arrive. Custom
 * properties set through the CSSOM are not inline markup, so the Content-Security-Policy, which
 * allows no inline styles, does not stand in the way.
 */

export const APPEARANCE_URL = '/api/v1/appearance';

/** The roles the server sends; anything else in the response is ignored. */
export const ROLES = ['user', 'agent', 'read', 'search', 'edit', 'execute', 'other'] as const;
export type Role = typeof ROLES[number];

export interface Appearance {
    readonly light: Readonly<Partial<Record<Role, string>>>;
    readonly dark: Readonly<Partial<Record<Role, string>>>;
}

const HEX = /^#[0-9a-f]{6}$/i;

function variant(value: unknown): Partial<Record<Role, string>> {
    const source = value as Record<string, unknown> | null;
    if (!source || typeof source !== 'object') throw new Error('Malformed appearance: ' + JSON.stringify(value));
    const colours: Partial<Record<Role, string>> = {};
    for (const role of ROLES) {
        const colour = source[role];
        // Only plain hex reaches the stylesheet, so a value cannot carry anything else into it.
        if (typeof colour === 'string' && HEX.test(colour)) colours[role] = colour;
    }
    return colours;
}

/** @throws on a body without a light and a dark variant */
export function parseAppearance(value: unknown): Appearance {
    const v = value as { light?: unknown; dark?: unknown } | null;
    if (!v) throw new Error('Malformed appearance: ' + JSON.stringify(value));
    return {light: variant(v.light), dark: variant(v.dark)};
}

/** Sets every colour of `appearance` on `root`, and removes the ones it no longer has. */
export function applyAppearance(appearance: Appearance, root: HTMLElement = document.documentElement): void {
    for (const theme of ['light', 'dark'] as const) {
        for (const role of ROLES) {
            const name = `--ide-${theme}-${role}`;
            const colour = appearance[theme][role];
            if (colour) root.style.setProperty(name, colour);
            else root.style.removeProperty(name);
        }
    }
}

export interface AppearanceDeps {
    fetch: (url: string) => Promise<Response>;
}

/**
 * Loads the colours and applies them. They change only when the user edits the IDE settings, so
 * this runs when the page loads and whenever it comes back into view. A failure keeps the colours
 * already applied (or the defaults) and is logged: the page works without them.
 */
export async function loadAppearance(deps: AppearanceDeps, root?: HTMLElement): Promise<void> {
    try {
        const response = await deps.fetch(APPEARANCE_URL);
        // An unpaired device is sent to pairing by the stores; nothing to do here.
        if (!response.ok) {
            console.warn(`[AgentBridge] IDE colours not loaded: ${APPEARANCE_URL} answered HTTP ${response.status}`);
            return;
        }
        applyAppearance(parseAppearance(await response.json()), root);
    } catch (cause) {
        console.warn('[AgentBridge] IDE colours not loaded', cause);
    }
}
