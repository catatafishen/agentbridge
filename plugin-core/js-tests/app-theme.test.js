import {beforeEach, describe, expect, it} from 'vitest';
import {
    applyPreference,
    parsePreference,
    readPreference,
    resolveTheme,
    savePreference,
    THEME_STORAGE_KEY,
} from '../chat-ui/src/app/theme.ts';

describe('theme preference', () => {
    beforeEach(() => {
        localStorage.clear();
        delete document.documentElement.dataset.theme;
        document.head.innerHTML = '<meta name="theme-color" content="">';
    });

    it('falls back to the device setting for a missing or unknown stored value', () => {
        expect(parsePreference(null)).toBe('system');
        expect(parsePreference('purple')).toBe('system');
        expect(parsePreference('dark')).toBe('dark');
    });

    it('follows the device when storage is unavailable', () => {
        const blocked = {
            getItem: () => {
                throw new Error('blocked');
            },
        };
        expect(readPreference(blocked)).toBe('system');
    });

    it('an explicit choice wins over the device setting', () => {
        expect(resolveTheme('light', true)).toBe('light');
        expect(resolveTheme('dark', false)).toBe('dark');
    });

    it('"system" resolves to whatever the device prefers', () => {
        expect(resolveTheme('system', true)).toBe('dark');
        expect(resolveTheme('system', false)).toBe('light');
    });

    it('an explicit choice sets the override attribute and the browser chrome colour', () => {
        applyPreference('dark');
        expect(document.documentElement.dataset.theme).toBe('dark');
        expect(document.querySelector('meta[name="theme-color"]').getAttribute('content')).toBe('#111318');
    });

    it('"system" removes the override so the stylesheet decides', () => {
        applyPreference('dark');
        applyPreference('system');
        expect(document.documentElement.dataset.theme).toBeUndefined();
    });

    it('saving persists an explicit choice and clears it again for "system"', () => {
        savePreference('light');
        expect(localStorage.getItem(THEME_STORAGE_KEY)).toBe('light');
        expect(readPreference()).toBe('light');
        savePreference('system');
        expect(localStorage.getItem(THEME_STORAGE_KEY)).toBeNull();
    });
});
