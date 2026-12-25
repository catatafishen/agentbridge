/**
 * The web UI's own light and dark theme. It follows the device setting unless the person picks
 * one, and never touches the IDE's theme.
 */

export type ThemePreference = 'system' | 'light' | 'dark';

export const THEME_STORAGE_KEY = 'ab-theme';

/** Page background per theme; mirrored into `<meta name="theme-color">` for the browser chrome. */
const THEME_COLOR: Record<'light' | 'dark', string> = {light: '#ffffff', dark: '#111318'};

export function parsePreference(stored: string | null): ThemePreference {
    return stored === 'light' || stored === 'dark' ? stored : 'system';
}

export function readPreference(storage: Pick<Storage, 'getItem'> = localStorage): ThemePreference {
    try {
        return parsePreference(storage.getItem(THEME_STORAGE_KEY));
    } catch {
        // Storage can be unavailable (private mode, blocked cookies); follow the device then.
        return 'system';
    }
}

export function resolveTheme(preference: ThemePreference, systemPrefersDark: boolean): 'light' | 'dark' {
    if (preference === 'system') return systemPrefersDark ? 'dark' : 'light';
    return preference;
}

function systemPrefersDark(): boolean {
    return typeof matchMedia === 'function' && matchMedia('(prefers-color-scheme: dark)').matches;
}

/**
 * Applies a preference to the document. `system` removes the override so the stylesheet's
 * `prefers-color-scheme` rules decide.
 */
export function applyPreference(preference: ThemePreference, doc: Document = document): void {
    if (preference === 'system') {
        delete doc.documentElement.dataset.theme;
    } else {
        doc.documentElement.dataset.theme = preference;
    }
    const meta = doc.querySelector('meta[name="theme-color"]');
    meta?.setAttribute('content', THEME_COLOR[resolveTheme(preference, systemPrefersDark())]);
}

export function savePreference(preference: ThemePreference, storage: Pick<Storage, 'setItem' | 'removeItem'> = localStorage): void {
    try {
        if (preference === 'system') storage.removeItem(THEME_STORAGE_KEY);
        else storage.setItem(THEME_STORAGE_KEY, preference);
    } catch {
        // Not persisted when storage is unavailable; the choice still applies to this page.
    }
    applyPreference(preference);
}
