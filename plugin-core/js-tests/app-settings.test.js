import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {connectionSummary, parseOptions} from '../chat-ui/src/app/settings/model.ts';
import {SettingsApi} from '../chat-ui/src/app/settings/SettingsApi.ts';
import {AgentCard} from '../chat-ui/src/app/settings/AgentCard.ts';
import {OptionsCard, optionsKey} from '../chat-ui/src/app/settings/OptionsCard.ts';
import {ChatActions} from '../chat-ui/src/app/chat/actions.ts';

const effort = (current = '') => ({
    key: 'effort', label: 'Effort', current,
    values: [{id: '', label: 'Default'}, {id: 'low', label: 'Low'}, {id: 'high', label: 'High'}],
});
const state = (overrides = {}) => ({
    project: 'p', version: '1', connected: true, agent: 'Claude Code', running: false, model: 'm1',
    models: [{id: 'm1', name: 'Sonnet'}], profiles: [], ...overrides,
});

function jsonResponse(status, body) {
    return {status, ok: status >= 200 && status < 300, json: async () => body};
}

beforeEach(() => vi.spyOn(console, 'error').mockImplementation(() => {
}));
afterEach(() => vi.restoreAllMocks());

describe('settings model', () => {
    it('reads the options and refuses a malformed one', () => {
        expect(parseOptions({options: [effort('low')]})[0].current).toBe('low');
        expect(() => parseOptions({options: [{key: 'effort'}]})).toThrow(/Malformed session option/);
        expect(() => parseOptions({})).toThrow(/Malformed session options/);
    });

    it('names the agent and its model, or the model id when the agent does not list it', () => {
        expect(connectionSummary('Claude Code', 'm1', [{id: 'm1', name: 'Sonnet'}]))
            .toBe('Claude Code is connected, using Sonnet.');
        expect(connectionSummary('Claude Code', 'm2', [])).toBe('Claude Code is connected, using m2.');
        expect(connectionSummary('', '', [])).toBe('An agent is connected.');
    });

    it('reads the options again only when the agent or its model changed', () => {
        expect(optionsKey(state())).toBe(optionsKey(state({running: true})));
        expect(optionsKey(state())).not.toBe(optionsKey(state({model: 'm2'})));
        expect(optionsKey(state())).not.toBe(optionsKey(state({agent: 'Copilot'})));
        expect(optionsKey(state({connected: false}))).toBe('');
    });
});

describe('SettingsApi', () => {
    it('posts a pick and returns the options as they are afterwards', async () => {
        const fetch = vi.fn().mockResolvedValue(jsonResponse(200, {options: [effort('high')]}));
        const options = await new SettingsApi({fetch, onUnauthorized: vi.fn()}).select('effort', 'high');
        expect(options[0].current).toBe('high');
        const [url, init] = fetch.mock.calls[0];
        expect(url).toBe('/api/v1/settings/options');
        expect(init.method).toBe('POST');
        expect(JSON.parse(init.body)).toEqual({key: 'effort', value: 'high'});
    });

    it('goes to the pairing page when the device is no longer recognised', async () => {
        const onUnauthorized = vi.fn();
        const api = new SettingsApi({fetch: vi.fn().mockResolvedValue(jsonResponse(401, {})), onUnauthorized});
        await expect(api.options()).rejects.toThrow(/no longer paired/);
        expect(onUnauthorized).toHaveBeenCalledOnce();
    });

    it('rejects when the IDE refuses', async () => {
        const api = new SettingsApi({fetch: vi.fn().mockResolvedValue(jsonResponse(404, {})), onUnauthorized: vi.fn()});
        await expect(api.select('mode', 'plan')).rejects.toThrow(/HTTP 404/);
    });
});

describe('AgentCard', () => {
    const href = path => '/app' + path;

    it('names the connected agent and offers to disconnect it', async () => {
        const disconnect = vi.fn().mockResolvedValue(undefined);
        const card = new AgentCard({disconnect, href});
        card.update(state({running: true}));
        expect(card.element.textContent).toContain('Claude Code is connected, using Sonnet.');
        expect(card.element.textContent).toContain('disconnecting stops');
        const button = card.element.querySelector('button');
        expect(button.hidden).toBe(false);
        button.click();
        expect(disconnect).toHaveBeenCalledOnce();
        expect(button.disabled).toBe(true);
        card.update(state({connected: false, agent: ''}));
        expect(button.hidden).toBe(true);
        expect(button.disabled).toBe(false);
        expect(card.element.querySelector('a').getAttribute('href')).toBe('/app/chat');
    });

    it('says so when the IDE cannot be reached', async () => {
        const card = new AgentCard({disconnect: vi.fn().mockRejectedValue(new Error('offline')), href});
        card.update(state());
        const button = card.element.querySelector('button');
        button.click();
        await vi.waitFor(() => expect(card.element.querySelector('[role="alert"]').textContent)
            .toMatch(/Could not reach the IDE/));
        expect(button.disabled).toBe(false);
    });
});

describe('OptionsCard', () => {
    it('shows each option with the value in effect, and applies a pick', async () => {
        const api = {
            options: vi.fn().mockResolvedValue([effort('low')]),
            select: vi.fn().mockResolvedValue([effort('high')]),
        };
        const card = new OptionsCard(api);
        await card.update(state());
        const select = card.element.querySelector('select');
        expect(card.element.querySelector('label').textContent).toBe('Effort');
        expect(select.value).toBe('low');
        select.value = 'high';
        select.dispatchEvent(new Event('change'));
        await vi.waitFor(() => expect(api.select).toHaveBeenCalledWith('effort', 'high'));
        await vi.waitFor(() => expect(card.element.querySelector('select').value).toBe('high'));
    });

    it('reads the options once per agent and model', async () => {
        const options = vi.fn().mockResolvedValue([effort()]);
        const card = new OptionsCard({options, select: vi.fn()});
        await card.update(state());
        await card.update(state({running: true}));
        expect(options).toHaveBeenCalledOnce();
        await card.update(state({model: 'm2'}));
        expect(options).toHaveBeenCalledTimes(2);
        card.reset();
        await card.update(state({model: 'm2'}));
        expect(options).toHaveBeenCalledTimes(3);
    });

    it('asks to connect an agent while none is, without reading', async () => {
        const options = vi.fn();
        const card = new OptionsCard({options, select: vi.fn()});
        await card.update(state({connected: false}));
        expect(options).not.toHaveBeenCalled();
        expect(card.element.textContent).toContain('Connect an agent to see its options.');
    });

    it('says when the agent has no options, and when they cannot be read', async () => {
        const card = new OptionsCard({options: vi.fn().mockResolvedValue([]), select: vi.fn()});
        await card.update(state());
        expect(card.element.textContent).toContain('This agent has no options to set.');

        const failing = new OptionsCard({options: vi.fn().mockRejectedValue(new Error('offline')), select: vi.fn()});
        await failing.update(state());
        expect(failing.element.querySelector('[role="alert"]').textContent).toMatch(/Could not load/);
    });

    it('puts a pick back when it cannot be applied', async () => {
        const card = new OptionsCard({
            options: vi.fn().mockResolvedValue([effort('low')]),
            select: vi.fn().mockRejectedValue(new Error('HTTP 404')),
        });
        await card.update(state());
        const select = card.element.querySelector('select');
        select.value = 'high';
        select.dispatchEvent(new Event('change'));
        await vi.waitFor(() => expect(card.element.querySelector('[role="alert"]').textContent)
            .toMatch(/Could not change Effort/));
        expect(select.value).toBe('low');
        expect(select.disabled).toBe(false);
    });
});

describe('ChatActions.disconnect', () => {
    it('posts to the IDE’s disconnect', async () => {
        const post = vi.fn().mockResolvedValue(undefined);
        await new ChatActions(post).disconnect();
        expect(post).toHaveBeenCalledWith('/disconnect', {});
    });
});
