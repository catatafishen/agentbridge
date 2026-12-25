import {describe, expect, it, vi} from 'vitest';
import {CommandApi, isCommandPrefix, matchCommands, parseCommands} from '../chat-ui/src/app/chat/commands.ts';
import {SlashCompletion} from '../chat-ui/src/app/chat/SlashCompletion.ts';
import {Composer} from '../chat-ui/src/app/chat/Composer.ts';
import {ChatActions} from '../chat-ui/src/app/chat/actions.ts';

const COMMANDS = [
    {name: '/session-restart', description: 'Restart the current session (keep history)'},
    {name: '/session-clear', description: 'Clear the current session and start fresh'},
    {name: '/compact', description: 'Summarise the conversation'},
];

const flush = () => new Promise(resolve => setTimeout(resolve, 0));

function setUp(list = () => Promise.resolve(COMMANDS)) {
    const input = document.createElement('textarea');
    const source = {list: vi.fn(list)};
    const completion = new SlashCompletion(input, source);
    document.body.replaceChildren(completion.element, input);
    const type = async text => {
        input.value = text;
        input.dispatchEvent(new Event('input'));
        await flush();
    };
    const key = (name, extra = {}) => {
        const event = new KeyboardEvent('keydown', {key: name, cancelable: true, ...extra});
        return {used: completion.handleKey(event), prevented: event.defaultPrevented};
    };
    const names = () => Array.from(completion.element.children, option => option.querySelector('.command-name').textContent);
    return {input, source, completion, type, key, names};
}

describe('matchCommands', () => {
    it('matches names by prefix, ignoring case, in the order they came', () => {
        expect(matchCommands('/SESSION', COMMANDS).map(c => c.name)).toEqual(['/session-restart', '/session-clear']);
        expect(matchCommands('/', COMMANDS)).toHaveLength(3);
    });

    it('offers nothing once arguments are typed, on a second line, or without a leading slash', () => {
        expect(matchCommands('/compact now', COMMANDS)).toEqual([]);
        expect(matchCommands('/comp\nact', COMMANDS)).toEqual([]);
        expect(matchCommands('compact', COMMANDS)).toEqual([]);
        expect(isCommandPrefix('')).toBe(false);
    });
});

describe('parseCommands', () => {
    it('reads the list and refuses a malformed one', () => {
        expect(parseCommands({commands: COMMANDS})).toEqual(COMMANDS);
        expect(() => parseCommands({})).toThrow(/no command list/);
        expect(() => parseCommands({commands: [{name: '/x'}]})).toThrow(/Bad slash command/);
    });

    it('reads none when the device is no longer paired', async () => {
        const onUnauthorized = vi.fn();
        const api = new CommandApi({fetch: () => Promise.resolve(new Response('', {status: 401})), onUnauthorized});
        expect(await api.list()).toEqual([]);
        expect(onUnauthorized).toHaveBeenCalled();
    });
});

describe('SlashCompletion', () => {
    it('lists the matching commands under a typed slash and points the box at the first', async () => {
        const {input, completion, type, names} = setUp();
        await type('/s');
        expect(completion.open).toBe(true);
        expect(names()).toEqual(['/session-restart', '/session-clear']);
        expect(input.getAttribute('aria-controls')).toBe('composer-commands');
        expect(input.getAttribute('aria-activedescendant')).toBe('composer-commands-0');
        expect(completion.element.children[0].getAttribute('aria-selected')).toBe('true');
    });

    it('reads the commands once per command being typed', async () => {
        const {source, type} = setUp();
        await type('/');
        await type('/c');
        expect(source.list).toHaveBeenCalledTimes(1);
        await type('hello');
        await type('/');
        expect(source.list).toHaveBeenCalledTimes(2);
    });

    it('moves with the arrow keys, wrapping round, and picks with Enter', async () => {
        const {input, completion, type, key} = setUp();
        await type('/');
        key('ArrowUp');
        expect(input.getAttribute('aria-activedescendant')).toBe('composer-commands-2');
        key('ArrowDown');
        expect(input.getAttribute('aria-activedescendant')).toBe('composer-commands-0');
        key('ArrowDown');
        expect(key('Enter')).toEqual({used: true, prevented: true});
        expect(input.value).toBe('/session-clear ');
        expect(completion.open).toBe(false);
        expect(input.hasAttribute('aria-activedescendant')).toBe(false);
    });

    it('leaves Enter to send a command typed out in full', async () => {
        const {completion, type, key} = setUp();
        await type('/compact');
        expect(key('Enter').used).toBe(false);
        expect(completion.open).toBe(false);
    });

    it('closes on Escape and ignores keys while closed', async () => {
        const {completion, type, key} = setUp();
        await type('/');
        expect(key('Escape').used).toBe(true);
        expect(completion.open).toBe(false);
        expect(key('Enter').used).toBe(false);
    });

    it('picks a command that is clicked', async () => {
        const {input, completion, type} = setUp();
        await type('/co');
        completion.element.children[0].click();
        expect(input.value).toBe('/compact ');
    });

    it('stays closed when nothing matches or the commands cannot be read', async () => {
        const {completion, type} = setUp();
        await type('/zzz');
        expect(completion.open).toBe(false);
        const warn = vi.spyOn(console, 'warn').mockImplementation(() => undefined);
        const failing = setUp(() => Promise.reject(new Error('offline')));
        await failing.type('/');
        expect(failing.completion.open).toBe(false);
        expect(warn).toHaveBeenCalled();
        warn.mockRestore();
    });

    it('ignores commands that arrive after the slash was deleted', async () => {
        let resolve;
        const {completion, type, input} = setUp(() => new Promise(r => resolve = r));
        await type('/');
        input.value = '';
        input.dispatchEvent(new Event('input'));
        resolve(COMMANDS);
        await flush();
        expect(completion.open).toBe(false);
    });
});

describe('Composer with completion', () => {
    it('picks the command on Enter instead of sending', async () => {
        const post = vi.fn(() => Promise.resolve());
        const composer = new Composer(new ChatActions(post), {list: () => Promise.resolve(COMMANDS)});
        document.body.replaceChildren(composer.element);
        const input = composer.element.querySelector('textarea');
        input.value = '/comp';
        input.dispatchEvent(new Event('input'));
        await flush();
        input.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', cancelable: true}));
        expect(post).not.toHaveBeenCalled();
        expect(input.value).toBe('/compact ');
    });
});
