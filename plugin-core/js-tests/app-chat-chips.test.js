import {describe, expect, it, vi} from 'vitest';
import {chipKind, chipLabel, MAX_LABEL, statusLabel, statusMark} from '../chat-ui/src/app/chat/toolChip.ts';
import {APPEARANCE_URL, applyAppearance, loadAppearance, parseAppearance,} from '../chat-ui/src/app/appearance.ts';

describe('chipKind', () => {
    it('groups kinds as the IDE colours them', () => {
        expect(chipKind('read')).toBe('read');
        expect(chipKind('search')).toBe('search');
        expect(chipKind('execute')).toBe('execute');
        for (const kind of ['edit', 'write', 'delete', 'move']) expect(chipKind(kind)).toBe('edit');
    });

    it('colours an unknown or missing kind as other', () => {
        expect(chipKind('think')).toBe('other');
        expect(chipKind(null)).toBe('other');
        expect(chipKind(undefined)).toBe('other');
    });
});

describe('statusMark', () => {
    it('spins while the call is waiting or running, and before it has a status', () => {
        expect(statusMark('pending', true)).toBe('spinner');
        expect(statusMark('running', false)).toBe('spinner');
        expect(statusMark(null, true)).toBe('spinner');
    });

    it('fills the circle of a tool the plugin ran and outlines one the agent ran', () => {
        for (const status of ['complete', 'completed', 'success', 'done', 'COMPLETE']) {
            expect(statusMark(status, true)).toBe('filled');
            expect(statusMark(status, false)).toBe('outline');
        }
    });

    it('breaks the circle of a call that failed, was denied or ended some other way', () => {
        for (const status of ['failed', 'denied', 'paused']) {
            expect(statusMark(status, true)).toBe('filled-broken');
            expect(statusMark(status, false)).toBe('outline-broken');
        }
    });
});

describe('statusLabel', () => {
    it('names known statuses and passes an unknown one through', () => {
        expect(statusLabel('complete')).toBe('Done');
        expect(statusLabel('denied')).toBe('Denied');
        expect(statusLabel('pending')).toBe('Waiting');
        expect(statusLabel(undefined)).toBe('Running');
        expect(statusLabel('paused')).toBe('paused');
    });
});

describe('chipLabel', () => {
    it('keeps a label up to the limit and shortens a longer one to it', () => {
        const exact = 'x'.repeat(MAX_LABEL);
        expect(chipLabel(exact)).toBe(exact);
        const shortened = chipLabel('y'.repeat(MAX_LABEL + 1));
        expect(shortened).toHaveLength(MAX_LABEL);
        expect(shortened.endsWith('…')).toBe(true);
        expect(chipLabel('')).toBe('');
    });
});

describe('parseAppearance', () => {
    it('keeps the known roles in plain hex and drops everything else', () => {
        const appearance = parseAppearance({
            light: {user: '#C65050', agent: 'red', read: '#1e887e;background:url(x)', extra: '#000000'},
            dark: {user: '#e57373'},
        });
        expect(appearance.light).toEqual({user: '#C65050'});
        expect(appearance.dark).toEqual({user: '#e57373'});
    });

    it('refuses a body without both variants', () => {
        expect(() => parseAppearance(null)).toThrow(/Malformed/);
        expect(() => parseAppearance({light: {}})).toThrow(/Malformed/);
    });
});

describe('applyAppearance', () => {
    it('sets each colour for its theme and removes the ones no longer sent', () => {
        const root = document.createElement('html');
        applyAppearance({light: {user: '#111111', edit: '#222222'}, dark: {user: '#333333'}}, root);
        expect(root.style.getPropertyValue('--ide-light-user')).toBe('#111111');
        expect(root.style.getPropertyValue('--ide-light-edit')).toBe('#222222');
        expect(root.style.getPropertyValue('--ide-dark-user')).toBe('#333333');
        applyAppearance({light: {user: '#444444'}, dark: {}}, root);
        expect(root.style.getPropertyValue('--ide-light-user')).toBe('#444444');
        expect(root.style.getPropertyValue('--ide-light-edit')).toBe('');
        expect(root.style.getPropertyValue('--ide-dark-user')).toBe('');
    });
});

describe('loadAppearance', () => {
    const response = (status, body) => ({ok: status < 400, status, json: async () => body});

    it('applies what the server sends', async () => {
        const root = document.createElement('html');
        const fetch = vi.fn(async () => response(200, {light: {agent: '#7b5dae'}, dark: {agent: '#9c78d8'}}));
        await loadAppearance({fetch}, root);
        expect(fetch).toHaveBeenCalledWith(APPEARANCE_URL);
        expect(root.style.getPropertyValue('--ide-light-agent')).toBe('#7b5dae');
        expect(root.style.getPropertyValue('--ide-dark-agent')).toBe('#9c78d8');
    });

    it('keeps the colours it has when the request fails', async () => {
        const warn = vi.spyOn(console, 'warn').mockImplementation(() => undefined);
        const root = document.createElement('html');
        root.style.setProperty('--ide-light-user', '#111111');
        await loadAppearance({fetch: async () => response(500, null)}, root);
        await loadAppearance({
            fetch: async () => {
                throw new Error('offline');
            }
        }, root);
        await loadAppearance({fetch: async () => response(200, 'nonsense')}, root);
        expect(root.style.getPropertyValue('--ide-light-user')).toBe('#111111');
        expect(warn).toHaveBeenCalledTimes(3);
        warn.mockRestore();
    });
});
