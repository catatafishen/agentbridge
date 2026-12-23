import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {
    formatSize,
    MAX_TOOL_CALLS,
    mergeToolCalls,
    NO_SESSION,
    parseSession,
    parseToolCall,
    parseToolCallDetail,
    planProgress,
    todoLabel,
} from '../chat-ui/src/app/activity/model.ts';
import {ActivityStore} from '../chat-ui/src/app/activity/ActivityStore.ts';
import {ToolCallList, toolCallSummary} from '../chat-ui/src/app/activity/ToolCallList.ts';
import {SessionPanel} from '../chat-ui/src/app/activity/SessionPanel.ts';
import {subAgents} from '../chat-ui/src/app/views/ActivityView.ts';

const call = (id, overrides = {}) => ({
    id, title: 'Read file ' + id, tool: 'read_file', kind: 'read', status: 'complete', started: 1000 + id,
    durationMs: 12, hooks: 0, ...overrides,
});
const detailOf = (id, overrides = {}) => ({
    ...call(id), input: '{"path":"a"}', originalInput: null, output: 'text', hookStages: [], ...overrides,
});
const session = (overrides = {}) => ({
    available: true, plan: {markdown: '- [x] one\n- [ ] two', truncated: false, done: 1, total: 2},
    todos: [{id: 't1', title: 'Write tests', description: null, status: 'in_progress'}],
    files: [{path: 'plan.md', size: 2048, modified: 5}], filesTruncated: false, ...overrides,
});

function jsonResponse(status, body) {
    return {status, ok: status >= 200 && status < 300, json: async () => body};
}

describe('parsing activity', () => {
    it('reads a tool call, leaving the duration of a running one empty', () => {
        expect(parseToolCall({...call(1, {status: 'running'}), durationMs: undefined, kind: undefined}))
            .toEqual(call(1, {status: 'running', durationMs: null, kind: null}));
    });

    it('rejects an unknown status and a missing id', () => {
        expect(() => parseToolCall(call(1, {status: 'paused'}))).toThrow(/Malformed tool call/);
        expect(() => parseToolCall({...call(1), id: '1'})).toThrow(/Malformed tool call/);
    });

    it('reads a call’s input, output and hook stages', () => {
        const detail = parseToolCallDetail(detailOf(3, {
            originalInput: '{}',
            hookStages: [{trigger: 'pre', script: 'check.js', outcome: 'allowed', durationMs: 4}],
        }));
        expect(detail.originalInput).toBe('{}');
        expect(detail.hookStages).toEqual([{
            trigger: 'pre',
            script: 'check.js',
            outcome: 'allowed',
            durationMs: 4,
            detail: null
        }]);
        expect(() => parseToolCallDetail(call(3))).toThrow(/Malformed tool call/);
    });

    it('reads a session with or without a plan, and rejects a file without a size', () => {
        expect(parseSession(session())).toEqual(session());
        expect(parseSession({...session(), plan: undefined}).plan).toBeNull();
        expect(parseSession({available: false, todos: [], files: [], filesTruncated: false})).toEqual(NO_SESSION);
        expect(() => parseSession(session({files: [{path: 'a', modified: 1}]}))).toThrow(/Malformed session file/);
    });
});

describe('merging tool call batches', () => {
    it('replaces a call by id and adds new ones, oldest first', () => {
        const merged = mergeToolCalls([call(1, {status: 'running'}), call(2)], [call(3), call(1)], false);
        expect(merged.map(c => [c.id, c.status])).toEqual([[1, 'complete'], [2, 'complete'], [3, 'complete']]);
    });

    it('drops what was there when the list was cleared', () => {
        expect(mergeToolCalls([call(1), call(2)], [call(5)], true).map(c => c.id)).toEqual([5]);
    });

    it('keeps only the newest calls', () => {
        const many = Array.from({length: MAX_TOOL_CALLS}, (_, i) => call(i));
        const merged = mergeToolCalls(many, [call(MAX_TOOL_CALLS)], false);
        expect(merged).toHaveLength(MAX_TOOL_CALLS);
        expect(merged[0].id).toBe(1);
        expect(merged.at(-1).id).toBe(MAX_TOOL_CALLS);
    });
});

describe('activity labels', () => {
    it('names the task statuses it knows and shows others as sent', () => {
        expect(todoLabel('in_progress')).toBe('In progress');
        expect(todoLabel('pending')).toBe('To do');
        expect(todoLabel('waiting')).toBe('waiting');
    });

    it('shows plan progress only for a plan with task items', () => {
        expect(planProgress({markdown: '', truncated: false, done: 3, total: 7})).toBe('3 of 7 done');
        expect(planProgress({markdown: 'prose', truncated: false, done: 0, total: 0})).toBe('');
    });

    it('formats sizes, and nothing for an unknown one', () => {
        expect(formatSize(-1)).toBe('');
        expect(formatSize(512)).toBe('512 B');
        expect(formatSize(2048)).toBe('2.0 KB');
        expect(formatSize(20 * 1024)).toBe('20 KB');
        expect(formatSize(3 * 1024 * 1024)).toBe('3.0 MB');
    });

    it('summarises the calls, counting the running ones', () => {
        expect(toolCallSummary([])).toMatch(/No tool calls yet/);
        expect(toolCallSummary([call(1)])).toBe('1 recent call');
        expect(toolCallSummary([call(1), call(2, {status: 'running'})])).toBe('2 recent calls, 1 running');
    });
});

describe('ActivityStore', () => {
    let handler;
    let sync;
    let responses;
    let onUnauthorized;
    let store;

    const snapshot = (seq, ...tools) => Promise.resolve(jsonResponse(200, {tools, seq}));

    beforeEach(() => {
        responses = [];
        onUnauthorized = vi.fn();
        vi.spyOn(console, 'error').mockImplementation(() => {
        });
        store = new ActivityStore({
            fetch: vi.fn(() => responses.shift()),
            events: {
                on: (type, listener) => {
                    expect(type).toBe('activity.tools');
                    handler = listener;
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

    it('is empty and not loaded until the first snapshot arrives', async () => {
        const listener = vi.fn();
        store.subscribeToolCalls(listener);
        expect(listener).toHaveBeenLastCalledWith([], false);
        responses.push(snapshot(2, call(1)));
        sync();
        await vi.waitFor(() => expect(listener).toHaveBeenLastCalledWith([call(1)], true));
    });

    it('merges newer batches and ignores one the snapshot already includes', async () => {
        responses.push(snapshot(5, call(1, {status: 'running'})));
        await store.load();
        handler({tools: [call(9)], replace: true}, 5);
        expect(store.getToolCalls().map(c => c.id)).toEqual([1]);
        handler({tools: [call(1), call(2)], replace: false}, 6);
        expect(store.getToolCalls().map(c => [c.id, c.status])).toEqual([[1, 'complete'], [2, 'complete']]);
        handler({tools: [call(7)], replace: true}, 7);
        expect(store.getToolCalls().map(c => c.id)).toEqual([7]);
    });

    it('applies a batch that arrived while the snapshot was loading', async () => {
        let deliver;
        responses.push(new Promise(resolve => deliver = resolve));
        const loading = store.load();
        handler({tools: [call(2)], replace: false}, 8);
        deliver(jsonResponse(200, {tools: [call(1)], seq: 7}));
        await loading;
        expect(store.getToolCalls().map(c => c.id)).toEqual([1, 2]);
    });

    it('reloads when a batch cannot be read', async () => {
        responses.push(snapshot(1), snapshot(4, call(3)));
        await store.load();
        handler({tools: [call(2)]}, 2);
        await vi.waitFor(() => expect(store.getToolCalls().map(c => c.id)).toEqual([3]));
    });

    it('loads the session for its listeners, and rejects when it cannot', async () => {
        const listener = vi.fn();
        store.subscribeSession(listener);
        expect(listener).toHaveBeenLastCalledWith(NO_SESSION, null);
        responses.push(Promise.resolve(jsonResponse(200, session())));
        await store.loadSession();
        expect(listener).toHaveBeenLastCalledWith(session(), expect.any(Date));
        responses.push(Promise.resolve(jsonResponse(500, {})));
        await expect(store.loadSession()).rejects.toThrow();
    });

    it('has no detail for a call that is no longer kept', async () => {
        responses.push(Promise.resolve(jsonResponse(200, detailOf(4))), Promise.resolve(jsonResponse(404, {})));
        expect((await store.toolCall(4)).output).toBe('text');
        expect(store.deps.fetch).toHaveBeenCalledWith('/api/v1/activity/tool?id=4');
        expect(await store.toolCall(5)).toBeNull();
    });

    it('goes to the pairing page when the device is no longer recognised', async () => {
        responses.push(Promise.resolve(jsonResponse(401, {})));
        await store.load();
        expect(onUnauthorized).toHaveBeenCalledOnce();
        expect(store.getToolCalls()).toEqual([]);
    });
});

describe('ToolCallList', () => {
    const titles = list => [...list.element.querySelectorAll('.chip-title')].map(t => t.textContent);

    it('lists the newest call first', () => {
        const list = new ToolCallList(vi.fn());
        list.update([call(1), call(2)], true);
        expect(titles(list)).toEqual(['Read file 2', 'Read file 1']);
        expect(list.element.querySelector('.view-lead').textContent).toBe('2 recent calls');
    });

    it('fetches a call’s detail when opened and keeps it open as calls arrive', async () => {
        const loadDetail = vi.fn(async id => detailOf(id));
        const list = new ToolCallList(loadDetail);
        list.update([call(1)], true);
        const details = list.element.querySelector('details');
        details.open = true;
        details.dispatchEvent(new Event('toggle'));
        await vi.waitFor(() => expect(details.textContent).toContain('{"path":"a"}'));
        list.update([call(1), call(2)], true);
        expect(list.element.querySelectorAll('details')[1]).toBe(details);
        expect(details.open).toBe(true);
        expect(loadDetail).toHaveBeenCalledOnce();
    });

    it('fetches an open call again when it finishes', async () => {
        const loadDetail = vi.fn(async id => detailOf(id, {output: loadDetail.mock.calls.length === 1 ? '' : 'done'}));
        const list = new ToolCallList(loadDetail);
        list.update([call(1, {status: 'running'})], true);
        const details = list.element.querySelector('details');
        details.open = true;
        details.dispatchEvent(new Event('toggle'));
        await vi.waitFor(() => expect(loadDetail).toHaveBeenCalledOnce());
        list.update([call(1)], true);
        await vi.waitFor(() => expect(details.textContent).toContain('done'));
        expect(loadDetail).toHaveBeenCalledTimes(2);
    });

    it('says when a call is no longer kept', async () => {
        const list = new ToolCallList(vi.fn(async () => null));
        list.update([call(1)], true);
        const details = list.element.querySelector('details');
        details.open = true;
        details.dispatchEvent(new Event('toggle'));
        await vi.waitFor(() => expect(details.textContent).toContain('no longer kept'));
    });
});

describe('SessionPanel', () => {
    it('stays hidden until the first read, so the list below it does not jump', () => {
        const panel = new SessionPanel(vi.fn());
        panel.update(NO_SESSION, null);
        expect(panel.element.hidden).toBe(true);
        panel.update(NO_SESSION, new Date());
        expect(panel.element.hidden).toBe(false);
    });

    it('explains that no session runs', () => {
        const panel = new SessionPanel(vi.fn());
        panel.update(NO_SESSION, new Date());
        expect(panel.element.textContent).toContain('No agent session is running');
    });

    it('shows the plan’s progress, the tasks and the files', () => {
        const panel = new SessionPanel(vi.fn());
        panel.update(session(), new Date());
        expect(panel.element.querySelector('progress').getAttribute('value')).toBe('1');
        expect(panel.element.querySelector('.plan-progress').textContent).toContain('1 of 2 done');
        expect(panel.element.querySelector('.todo .badge').textContent).toBe('In progress');
        expect(panel.element.querySelector('.file-path').textContent).toBe('plan.md');
    });

    it('suggests a plan when the agent has none', () => {
        const panel = new SessionPanel(vi.fn());
        panel.update(session({plan: null, todos: [], files: []}), new Date());
        expect(panel.element.textContent).toContain('has not written a plan');
        expect(panel.element.textContent).toContain('The session directory is empty');
    });

    it('reports a refresh that failed and lets the user try again', async () => {
        vi.spyOn(console, 'error').mockImplementation(() => {
        });
        const onRefresh = vi.fn().mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce();
        const panel = new SessionPanel(onRefresh);
        await panel.reload();
        expect(panel.element.hidden).toBe(false);
        expect(panel.element.querySelector('[role="alert"]').textContent).toMatch(/Could not read/);
        expect(panel.element.querySelector('button').disabled).toBe(false);
        await panel.reload();
        expect(panel.element.querySelector('[role="alert"]').textContent).toBe('');
        vi.restoreAllMocks();
    });
});

describe('sub-agents', () => {
    it('keeps only sub-agent entries, newest first', () => {
        const entries = [{id: 'a', type: 'subagent'}, {id: 'b', type: 'text'}, {id: 'c', type: 'subagent'}];
        expect(subAgents(entries).map(e => e.id)).toEqual(['c', 'a']);
    });
});
