import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {applyChatEvent, EMPTY_CHAT, NO_PENDING, parseSnapshot} from '../chat-ui/src/app/chat/model.ts';
import {ChatStore} from '../chat-ui/src/app/chat/ChatStore.ts';
import {ChatActions, messageEndpoint, postJson, sendLabel} from '../chat-ui/src/app/chat/actions.ts';
import {enterSends} from '../chat-ui/src/app/chat/Composer.ts';
import {Transcript} from '../chat-ui/src/app/chat/Transcript.ts';
import {formatCount, formatDuration, markdown, renderEntry, statsParts,} from '../chat-ui/src/app/chat/renderEntry.ts';

function jsonResponse(status, body) {
    return {status, ok: status >= 200 && status < 300, json: async () => body};
}

const text = (id, value) => ({id, type: 'text', ts: '', text: value});
const chatWith = (...entries) => ({...EMPTY_CHAT, entries});

describe('applyChatEvent', () => {
    it('adds a new entry at the end and replaces a known one in place', () => {
        let chat = applyChatEvent(EMPTY_CHAT, 'chat.entry', {id: 'a', type: 'tool', status: 'running'});
        chat = applyChatEvent(chat, 'chat.entry', {id: 'b', type: 'text', text: 'hi'});
        chat = applyChatEvent(chat, 'chat.entry', {id: 'a', type: 'tool', status: 'complete'});
        expect(chat.entries.map(e => e.id)).toEqual(['a', 'b']);
        expect(chat.entries[0].status).toBe('complete');
    });

    it('leaves the entries it did not touch as the same objects', () => {
        const before = chatWith(text('a', 'one'), text('b', 'two'));
        const after = applyChatEvent(before, 'chat.delta', {id: 'b', type: 'text', offset: 3, text: '!'});
        expect(after.entries[0]).toBe(before.entries[0]);
        expect(after.entries[1]).not.toBe(before.entries[1]);
    });

    it('creates the entry from the first streamed part', () => {
        const chat = applyChatEvent(EMPTY_CHAT, 'chat.delta', {id: 't', type: 'thinking', offset: 0, text: 'hm'});
        expect(chat.entries).toEqual([{id: 't', type: 'thinking', ts: '', text: 'hm'}]);
    });

    it('appends a streamed part that starts where the text ends', () => {
        const chat = applyChatEvent(chatWith(text('t', 'Hello')), 'chat.delta',
            {id: 't', type: 'text', offset: 5, text: ' world'});
        expect(chat.entries[0].text).toBe('Hello world');
    });

    it('does not repeat a streamed part that the snapshot already held', () => {
        const chat = applyChatEvent(chatWith(text('t', 'Hello world')), 'chat.delta',
            {id: 't', type: 'text', offset: 5, text: ' wor'});
        expect(chat.entries[0].text).toBe('Hello world');
    });

    it('rejects a streamed part that leaves a gap', () => {
        expect(() => applyChatEvent(chatWith(text('t', 'Hel')), 'chat.delta',
            {id: 't', type: 'text', offset: 5, text: ' world'})).toThrow(/starts at 5 but only 3/);
    });

    it('removes an entry', () => {
        const chat = applyChatEvent(chatWith(text('a', '1'), text('b', '2')), 'chat.remove', {id: 'a'});
        expect(chat.entries.map(e => e.id)).toEqual(['b']);
    });

    it('replaces the pending state as a whole', () => {
        const pending = {
            permissions: [{reqId: 'r', tool: 'Run', description: 'ls'}], question: null, nudges: [], queued: [],
        };
        expect(applyChatEvent(EMPTY_CHAT, 'chat.pending', pending).pending).toEqual(pending);
    });

    it('adds a notice as an entry with an id of its own', () => {
        let chat = applyChatEvent(EMPTY_CHAT, 'chat.notice', {level: 'error', message: 'Boom'});
        chat = applyChatEvent(chat, 'chat.notice', {level: 'info', message: 'Fine'});
        expect(chat.entries.map(e => e.message)).toEqual(['Boom', 'Fine']);
        expect(chat.entries[0].id).not.toBe(chat.entries[1].id);
        expect(chat.entries[0]).toMatchObject({type: 'notice', level: 'error'});
    });

    it('rejects malformed payloads and unknown events', () => {
        expect(() => applyChatEvent(EMPTY_CHAT, 'chat.entry', {type: 'text'})).toThrow(/Malformed chat entry/);
        expect(() => applyChatEvent(EMPTY_CHAT, 'chat.delta', {id: 't'})).toThrow(/Malformed chat delta/);
        expect(() => applyChatEvent(EMPTY_CHAT, 'chat.remove', {})).toThrow(/Malformed chat removal/);
        expect(() => applyChatEvent(EMPTY_CHAT, 'chat.pending', {permissions: []})).toThrow(/Malformed pending/);
        expect(() => applyChatEvent(EMPTY_CHAT, 'chat.notice', {level: 'error'})).toThrow(/Malformed chat notice/);
        expect(() => applyChatEvent(EMPTY_CHAT, 'state', {})).toThrow(/Not a chat event/);
    });
});

describe('parseSnapshot', () => {
    it('reads entries, pending state and position', () => {
        const snapshot = parseSnapshot({entries: [text('a', 'x')], truncated: true, pending: NO_PENDING, seq: 12});
        expect(snapshot.seq).toBe(12);
        expect(snapshot.chat.truncated).toBe(true);
        expect(snapshot.chat.entries[0].text).toBe('x');
    });

    it('rejects a snapshot without a position', () => {
        expect(() => parseSnapshot({entries: [], pending: NO_PENDING})).toThrow(/Malformed chat snapshot/);
    });
});

describe('ChatStore', () => {
    let handlers;
    let sync;
    let responses;
    let onUnauthorized;
    let store;

    const snapshot = (seq, ...entries) => jsonResponse(200, {entries, truncated: false, pending: NO_PENDING, seq});
    const emit = (type, data, seq) => handlers[type](data, seq);

    beforeEach(() => {
        handlers = {};
        responses = [];
        onUnauthorized = vi.fn();
        vi.spyOn(console, 'error').mockImplementation(() => {
        });
        store = new ChatStore({
            fetch: () => responses.shift(),
            events: {
                on: (type, listener) => {
                    handlers[type] = listener;
                    return () => {
                    };
                },
                onSync: listener => {
                    sync = listener;
                    return () => {
                    };
                },
            },
            onUnauthorized,
        });
    });

    afterEach(() => vi.restoreAllMocks());

    it('is empty and not loaded until the first snapshot arrives', () => {
        const listener = vi.fn();
        store.subscribe(listener);
        expect(listener).toHaveBeenCalledWith(EMPTY_CHAT, false);
    });

    it('loads the conversation when the stream starts from a snapshot', async () => {
        responses.push(Promise.resolve(snapshot(3, text('a', 'x'))));
        const listener = vi.fn();
        store.subscribe(listener);
        sync();
        await vi.waitFor(() => expect(store.get().entries).toHaveLength(1));
        expect(listener).toHaveBeenLastCalledWith(store.get(), true);
    });

    it('applies events after the snapshot and ignores the ones it already contains', async () => {
        responses.push(Promise.resolve(snapshot(10, text('a', 'Hello'))));
        await store.load();
        emit('chat.delta', {id: 'a', type: 'text', offset: 5, text: ' again'}, 10);
        expect(store.get().entries[0].text).toBe('Hello');
        emit('chat.delta', {id: 'a', type: 'text', offset: 5, text: ' world'}, 11);
        expect(store.get().entries[0].text).toBe('Hello world');
    });

    it('holds events that arrive while loading and applies them on top of the snapshot', async () => {
        let deliver;
        responses.push(new Promise(resolve => deliver = resolve));
        const loading = store.load();
        emit('chat.entry', {id: 'old', type: 'text', text: 'in snapshot already'}, 4);
        emit('chat.entry', {id: 'new', type: 'text', text: 'after snapshot'}, 6);
        deliver(snapshot(5, text('a', 'x')));
        await loading;
        expect(store.get().entries.map(e => e.id)).toEqual(['a', 'new']);
    });

    it('reloads when the server says the transcript changed wholesale', async () => {
        responses.push(Promise.resolve(snapshot(1, text('a', 'x'))), Promise.resolve(snapshot(2)));
        await store.load();
        emit('chat.reset', {}, 2);
        await vi.waitFor(() => expect(store.get().entries).toHaveLength(0));
    });

    it('reloads when an event cannot be applied', async () => {
        responses.push(Promise.resolve(snapshot(1, text('a', 'Hel'))), Promise.resolve(snapshot(9, text('a', 'Hello'))));
        await store.load();
        emit('chat.delta', {id: 'a', type: 'text', offset: 4, text: 'o'}, 2);
        await vi.waitFor(() => expect(store.get().entries[0].text).toBe('Hello'));
    });

    it('lets a newer load win over one still in flight', async () => {
        let deliverFirst;
        responses.push(new Promise(resolve => deliverFirst = resolve), Promise.resolve(snapshot(8, text('b', 'new'))));
        const first = store.load();
        await store.load();
        deliverFirst(snapshot(2, text('a', 'old')));
        await first;
        expect(store.get().entries.map(e => e.id)).toEqual(['b']);
    });

    it('keeps what is shown when loading fails', async () => {
        responses.push(Promise.resolve(snapshot(1, text('a', 'x'))), Promise.resolve(jsonResponse(500, {})));
        await store.load();
        await store.load();
        expect(store.get().entries).toHaveLength(1);
    });

    it('goes to the pairing page when the device is no longer recognised', async () => {
        responses.push(Promise.resolve(jsonResponse(401, {})));
        await store.load();
        expect(onUnauthorized).toHaveBeenCalledOnce();
    });
});

describe('sending a message', () => {
    it('is a new prompt while the agent is idle', () => {
        expect(messageEndpoint({running: false, questionOpen: false})).toBe('/prompt');
        expect(sendLabel({running: false, questionOpen: false})).toBe('Send');
    });

    it('steers the turn while the agent is working', () => {
        expect(messageEndpoint({running: true, questionOpen: false})).toBe('/nudge');
        expect(sendLabel({running: true, questionOpen: false})).toBe('Steer');
    });

    it('answers an open question, which takes precedence over steering', () => {
        expect(messageEndpoint({running: false, questionOpen: true})).toBe('/nudge');
        expect(sendLabel({running: true, questionOpen: true})).toBe('Answer');
    });

    it('posts each action to its endpoint', async () => {
        const post = vi.fn(async () => {
        });
        const actions = new ChatActions(post);
        await actions.sendMessage('hi', {running: false, questionOpen: false});
        await actions.stop();
        await actions.answerPermission('r1', 'session');
        await actions.cancelNudge('n1');
        await actions.connect('claude');
        await actions.selectModel('m1');
        expect(post.mock.calls).toEqual([
            ['/prompt', {text: 'hi'}],
            ['/stop', {}],
            ['/permission', {reqId: 'r1', response: 'session'}],
            ['/cancel-nudge', {id: 'n1'}],
            ['/connect', {profileId: 'claude'}],
            ['/set-model', {modelId: 'm1'}],
        ]);
    });
});

describe('postJson', () => {
    it('sends the body as JSON', async () => {
        const send = vi.fn(async () => jsonResponse(204, null));
        await postJson('/prompt', {text: 'hi'}, send);
        expect(send).toHaveBeenCalledWith('/prompt', {
            method: 'POST', headers: {'Content-Type': 'application/json'}, body: '{"text":"hi"}',
        });
    });

    it('rejects when the server did not accept the request', async () => {
        await expect(postJson('/stop', {}, async () => jsonResponse(500, null))).rejects.toThrow(/HTTP 500/);
    });

    it('goes to the pairing page when the device is no longer recognised', async () => {
        const onUnauthorized = vi.fn();
        await expect(postJson('/stop', {}, async () => jsonResponse(401, null), onUnauthorized)).rejects.toThrow();
        expect(onUnauthorized).toHaveBeenCalledOnce();
    });
});

describe('enterSends', () => {
    const enter = {key: 'Enter', shiftKey: false, isComposing: false};

    it('sends on Enter with a hardware keyboard', () => {
        expect(enterSends(enter, false)).toBe(true);
    });

    it('makes a new line on Shift+Enter, on a touch keyboard, and while composing text', () => {
        expect(enterSends({...enter, shiftKey: true}, false)).toBe(false);
        expect(enterSends(enter, true)).toBe(false);
        expect(enterSends({...enter, isComposing: true}, false)).toBe(false);
        expect(enterSends({...enter, key: 'a'}, false)).toBe(false);
    });
});

describe('formatting', () => {
    it('formats durations by their largest unit', () => {
        expect(formatDuration(4200)).toBe('4s');
        expect(formatDuration(125_000)).toBe('2m 5s');
        expect(formatDuration(3_720_000)).toBe('1h 2m');
    });

    it('shortens large counts', () => {
        expect(formatCount(950)).toBe('950');
        expect(formatCount(1500)).toBe('1.5k');
        expect(formatCount(18_400)).toBe('18k');
        expect(formatCount(2_300_000)).toBe('2.3M');
    });

    it('lists only the turn statistics that have a value', () => {
        expect(statsParts({id: 's', type: 'stats', ts: '', durationMs: 5000, toolCalls: 1}))
            .toEqual(['5s', '1 tool call']);
        expect(statsParts({
            id: 's', type: 'stats', ts: '', model: 'Large', inputTokens: 1200, outputTokens: 30,
            costUsd: 0.5, toolCalls: 2, linesAdded: 4, linesRemoved: 0,
        })).toEqual(['Large', '1.2k in, 30 out', '$0.50', '2 tool calls', '+4 −0 lines']);
        expect(statsParts({id: 's', type: 'stats', ts: ''})).toEqual([]);
    });
});

describe('markdown', () => {
    it('opens web links in a new tab without handing over the opener', () => {
        const link = markdown('[docs](https://example.com/a)', 'markdown').querySelector('a');
        expect(link.getAttribute('href')).toBe('https://example.com/a');
        expect(link.target).toBe('_blank');
        expect(link.rel).toBe('noopener noreferrer');
    });

    it('does not keep a link that is not a web address', () => {
        const link = markdown('[click](javascript:alert)', 'markdown').querySelector('a');
        expect(link?.hasAttribute('href') ?? false).toBe(false);
    });

    it('shows markup in the text as text', () => {
        const rendered = markdown('<img src=x onerror=alert(1)>', 'markdown');
        expect(rendered.querySelector('img')).toBeNull();
        expect(rendered.textContent).toContain('<img');
    });
});

describe('renderEntry', () => {
    it('draws a prompt as text, never as markup, with its files', () => {
        const node = renderEntry({
            id: 'p', type: 'prompt', ts: '', text: '<b>hi</b>', files: [{name: 'A.java', path: '/src/A.java'}],
        });
        expect(node.querySelector('b')).toBeNull();
        expect(node.querySelector('.msg-text').textContent).toBe('<b>hi</b>');
        expect(node.querySelector('.file-chips li').textContent).toBe('A.java');
    });

    it('draws nothing for text that is still empty', () => {
        expect(renderEntry({id: 't', type: 'text', ts: '', text: ''})).toBeNull();
        expect(renderEntry({id: 'k', type: 'thinking', ts: '', text: ''})).toBeNull();
    });

    it('draws a tool call as a closed chip, with its status and details inside', () => {
        const node = renderEntry({
            id: 'c', type: 'tool', ts: '', title: 'Read file', kind: 'read', status: 'complete', tool: 'read_file',
            arguments: '{"a":1}', result: 'content', resultTruncated: true,
        });
        expect(node.tagName).toBe('DETAILS');
        expect(node.className).toBe('tool-chip');
        expect(node.open).toBe(false);
        expect(node.dataset.kind).toBe('read');
        expect(node.querySelector('.tool-chip-label').textContent).toBe('Read file');
        expect(node.querySelector('summary .visually-hidden').textContent).toBe(', Done');
        expect([...node.querySelectorAll('pre')].map(pre => pre.textContent)).toEqual(['{"a":1}', 'content']);
        expect(node.textContent).toContain('Shortened');
    });

    it('fills the mark of a tool the plugin ran and outlines one the agent ran itself', () => {
        const own = renderEntry({id: 'c', type: 'tool', ts: '', title: 'Read', status: 'complete', tool: 'read_file'});
        const other = renderEntry({id: 'd', type: 'tool', ts: '', title: 'Bash', status: 'complete', tool: null});
        expect(own.querySelector('.tool-chip-mark').dataset.mark).toBe('filled');
        expect(other.querySelector('.tool-chip-mark').dataset.mark).toBe('outline');
    });

    it('puts the description in the tooltip and the opened chip, not the label', () => {
        const node = renderEntry({
            id: 'c', type: 'tool', ts: '', title: 'Read file', description: 'src/A.java', status: 'running',
        });
        expect(node.querySelector('.tool-chip-label').textContent).toBe('Read file');
        expect(node.querySelector('summary').title).toBe('Read file: src/A.java (Running)');
        expect(node.querySelector('.tool-chip-body').textContent).toContain('src/A.java');
    });

    it('shows a denied tool call as denied whatever its status, with the reason', () => {
        const node = renderEntry({
            id: 'c', type: 'tool', ts: '', title: 'Run', status: 'failed', denied: true, denialReason: 'Not allowed',
        });
        expect(node.querySelector('summary .visually-hidden').textContent).toBe(', Denied');
        expect(node.querySelector('.tool-chip-mark').dataset.mark).toBe('outline-broken');
        expect(node.textContent).toContain('Not allowed');
    });

    it('shows a status it has no label for as the server named it', () => {
        const node = renderEntry({id: 'c', type: 'tool', ts: '', title: 'Run', status: 'paused'});
        expect(node.querySelector('summary .visually-hidden').textContent).toBe(', paused');
    });

    it('draws a sub-agent and thinking as chips too', () => {
        const agent = renderEntry({
            id: 'a', type: 'subagent', ts: '', agentType: 'Explore', description: 'Find clocks', status: 'running',
        });
        const thinking = renderEntry({id: 'k', type: 'thinking', ts: '', text: 'Hmm'});
        expect(agent.dataset.type).toBe('subagent');
        expect(agent.querySelector('.tool-chip-label').textContent).toBe('Sub-agent: Find clocks');
        expect(agent.querySelector('.tool-chip-mark').dataset.mark).toBe('spinner');
        expect(thinking.dataset.type).toBe('thinking');
        expect(thinking.querySelector('.tool-chip-mark')).toBeNull();
        expect(thinking.querySelector('.tool-chip-body').textContent).toBe('Hmm');
    });

    it('tells a steering message from an automatic correction', () => {
        const human = renderEntry({id: 'n', type: 'nudge', ts: '', text: 'x', source: 'human'});
        const automatic = renderEntry({id: 'n', type: 'nudge', ts: '', text: 'x', source: 'native_tool_reprimand'});
        expect(human.querySelector('.msg-speaker').textContent).toBe('You, while the agent was working');
        expect(automatic.querySelector('.msg-speaker').textContent).toBe('Automatic correction');
    });

    it('marks an error notice', () => {
        const node = renderEntry({id: 'x', type: 'notice', ts: '', level: 'error', message: 'Boom'});
        expect(node.dataset.level).toBe('error');
        expect(node.textContent).toBe('Boom');
    });

    it('draws nothing for a type it does not know', () => {
        expect(renderEntry({id: 'u', type: 'unknown', ts: ''})).toBeNull();
    });
});

describe('Transcript', () => {
    const tool = (id, status) => ({id, type: 'tool', ts: '', title: id, status});
    const listOf = transcript => [...transcript.element.querySelector('.chat-list').children];

    it('draws entries in order and keeps the element of one that did not change', () => {
        const transcript = new Transcript();
        const a = tool('a', 'complete');
        transcript.update(chatWith(a), true, false);
        const first = listOf(transcript)[0];
        transcript.update(chatWith(a, tool('b', 'running')), true, false);
        expect(listOf(transcript).map(node => node.querySelector('.tool-chip-label').textContent)).toEqual(['a', 'b']);
        expect(listOf(transcript)[0]).toBe(first);
    });

    it('keeps a chip open when its entry is drawn again', () => {
        const transcript = new Transcript();
        transcript.update(chatWith(tool('a', 'running'), tool('b', 'running')), true, false);
        listOf(transcript)[0].open = true;
        transcript.update(chatWith(tool('a', 'complete'), tool('b', 'running')), true, false);
        expect(listOf(transcript)[0].open).toBe(true);
        expect(listOf(transcript)[0].querySelector('.tool-chip-mark').dataset.mark).toBe('outline');
        expect(listOf(transcript)).toHaveLength(2);
    });

    it('removes entries that are gone and inserts one that appears in the middle', () => {
        const transcript = new Transcript();
        const a = tool('a', 'complete');
        const c = tool('c', 'complete');
        transcript.update(chatWith(a, tool('gone', 'complete'), c), true, false);
        transcript.update(chatWith(a, tool('b', 'complete'), c), true, false);
        expect(listOf(transcript).map(node => node.querySelector('.tool-chip-label').textContent)).toEqual(['a', 'b', 'c']);
    });

    it('draws an entry once its text is no longer empty, in its place', () => {
        const transcript = new Transcript();
        const c = tool('c', 'complete');
        transcript.update(chatWith(text('t', ''), c), true, false);
        expect(listOf(transcript)).toHaveLength(1);
        transcript.update(chatWith(text('t', 'Hello'), c), true, false);
        expect(listOf(transcript).map(node => node.className)).toEqual(['msg msg-agent', 'tool-chip']);
    });

    it('says so when there are no messages, and when older ones are left out', () => {
        const transcript = new Transcript();
        const lead = transcript.element.querySelector('.chat-note');
        transcript.update(EMPTY_CHAT, false, false);
        expect(lead.hidden).toBe(true);
        transcript.update(EMPTY_CHAT, true, false);
        expect(lead.hidden).toBe(false);
        expect(lead.textContent).toMatch(/No messages yet/);
        transcript.update({...chatWith(tool('a', 'complete')), truncated: true}, true, false);
        expect(lead.textContent).toMatch(/Earlier messages/);
        transcript.update(chatWith(tool('a', 'complete')), true, false);
        expect(lead.hidden).toBe(true);
    });

    it('shows that the agent is working only while it is', () => {
        const transcript = new Transcript();
        const working = transcript.element.querySelector('.chat-working');
        transcript.update(EMPTY_CHAT, true, true);
        expect(working.hidden).toBe(false);
        transcript.update(EMPTY_CHAT, true, false);
        expect(working.hidden).toBe(true);
    });
});
