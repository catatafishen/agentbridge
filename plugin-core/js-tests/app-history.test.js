import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {
    parseSessionDetail,
    parseSessionPage,
    parseTurnTranscript,
    searchUrl,
    sessionFacts,
    sessionPath,
    shortHash,
} from '../chat-ui/src/app/history/model.ts';
import {HistoryApi} from '../chat-ui/src/app/history/HistoryApi.ts';
import {resultSummary, SEARCH_DELAY_MS, SessionList} from '../chat-ui/src/app/history/SessionList.ts';
import {SessionPage} from '../chat-ui/src/app/history/SessionPage.ts';
import {preferredProfile, resumeOffer} from '../chat-ui/src/app/history/ResumeCard.ts';
import {matchRoute} from '../chat-ui/src/app/router.ts';
import {ROUTES} from '../chat-ui/src/app/context.ts';

const summary = (id, overrides = {}) => ({
    id, label: 'Session ' + id, agent: 'Claude Code', started: 1000, lastActivity: 2000, turns: 3,
    linesAdded: 4, linesRemoved: 1, branches: ['main'], commits: [{hash: 'abcdef123456', message: 'Fix'}],
    commitCount: 1, current: false, ...overrides,
});
const pageOf = (sessions, overrides = {}) => ({sessions, hasMore: false, branches: ['main', 'fix/x'], ...overrides});
const detail = (overrides = {}) => ({
    id: 's1', label: 'Fix the login test', agent: 'Claude Code', started: 1000, lastActivity: 2000, current: true,
    turns: [
        {id: 't1', prompt: 'Why does it fail?', started: 1000, commits: [], linesAdded: 0, linesRemoved: 0},
        {
            id: 't2', prompt: 'Apply the fix.', started: 1500, branch: 'main',
            commits: [{hash: 'abcdef123456', message: 'Inject a clock'}], linesAdded: 6, linesRemoved: 2,
        },
    ],
    ...overrides,
});
const transcript = {
    entries: [{id: 'x1', type: 'text', ts: '2026-01-05T09:00:00Z', text: 'It reads the clock.'}],
    truncated: false
};

function jsonResponse(status, body) {
    return {status, ok: status >= 200 && status < 300, json: async () => body};
}

describe('parsing history', () => {
    it('reads a page of sessions', () => {
        const parsed = parseSessionPage(pageOf([summary('a', {matchedPrompt: 'login'})], {hasMore: true}));
        expect(parsed.hasMore).toBe(true);
        expect(parsed.sessions[0].matchedPrompt).toBe('login');
        expect(parsed.sessions[0].commits).toEqual([{hash: 'abcdef123456', message: 'Fix'}]);
        expect(parsed.branches).toEqual(['main', 'fix/x']);
    });

    it('rejects a session without its counts and a branch that is not a name', () => {
        expect(() => parseSessionPage(pageOf([{...summary('a'), turns: '3'}]))).toThrow(/Malformed session/);
        expect(() => parseSessionPage(pageOf([summary('a', {branches: [1]})]))).toThrow(/Malformed branches/);
    });

    it('reads a session’s turns, a missing branch as none', () => {
        const parsed = parseSessionDetail(detail());
        expect(parsed.turns.map(turn => turn.branch)).toEqual([null, 'main']);
        expect(() => parseSessionDetail(detail({turns: [{id: 't1'}]}))).toThrow(/Malformed turn/);
    });

    it('reads a turn’s transcript as chat entries', () => {
        expect(parseTurnTranscript(transcript).entries[0].text).toBe('It reads the clock.');
        expect(() => parseTurnTranscript({entries: []})).toThrow(/Malformed turn/);
    });
});

describe('history addresses and labels', () => {
    it('gives a session a path the router hands back whole', () => {
        const id = 'a/b c';
        expect(matchRoute(sessionPath(id), ROUTES).rest.join('/')).toBe(id);
    });

    it('leaves empty search fields out of the request', () => {
        expect(searchUrl({text: '  ', branch: ''}, 0)).toBe('/api/v1/history');
        expect(searchUrl({text: ' login test ', branch: 'fix/x'}, 30))
            .toBe('/api/v1/history?q=login+test&branch=fix%2Fx&offset=30');
    });

    it('counts turns and commits', () => {
        expect(sessionFacts({turns: 1, commitCount: 0})).toBe('1 turn');
        expect(sessionFacts({turns: 4, commitCount: 2})).toBe('4 turns · 2 commits');
        expect(shortHash('abcdef123456')).toBe('abcdef1');
    });

    it('says why nothing is listed', () => {
        expect(resultSummary(0, false, {text: '', branch: ''})).toMatch(/No sessions yet/);
        expect(resultSummary(0, false, {text: 'x', branch: ''})).toMatch(/No sessions match/);
        expect(resultSummary(2, false, {text: '', branch: ''})).toBe('2 sessions');
        expect(resultSummary(30, true, {text: '', branch: ''})).toBe('30 sessions shown, most recent first');
    });
});

describe('HistoryApi', () => {
    it('asks for a session by its encoded id, and has none for an unknown one', async () => {
        const fetch = vi.fn()
            .mockResolvedValueOnce(jsonResponse(200, detail()))
            .mockResolvedValueOnce(jsonResponse(404, {}));
        const api = new HistoryApi({fetch, onUnauthorized: vi.fn()});
        expect((await api.session('a b')).label).toBe('Fix the login test');
        expect(fetch).toHaveBeenCalledWith('/api/v1/history/session?id=a%20b');
        expect(await api.session('gone')).toBeNull();
    });

    it('goes to the pairing page when the device is no longer recognised', async () => {
        const onUnauthorized = vi.fn();
        const api = new HistoryApi({fetch: vi.fn().mockResolvedValue(jsonResponse(401, {})), onUnauthorized});
        expect((await api.search({text: '', branch: ''})).sessions).toEqual([]);
        expect(onUnauthorized).toHaveBeenCalledOnce();
    });
});

describe('SessionList', () => {
    const href = path => '/app' + path;
    const labels = list => [...list.element.querySelectorAll('.session-label')].map(label => label.textContent);

    beforeEach(() => vi.spyOn(console, 'error').mockImplementation(() => {
    }));
    afterEach(() => {
        vi.useRealTimers();
        vi.restoreAllMocks();
    });

    it('lists the sessions, each linking to its page, and marks the current one', async () => {
        const list = new SessionList({search: vi.fn().mockResolvedValue(pageOf([summary('a', {current: true}), summary('b')]))}, href);
        await list.load();
        expect(labels(list)).toEqual(['Session a', 'Session b']);
        expect(list.linkTo('a').getAttribute('href')).toBe('/app/history/a');
        expect(list.element.querySelector('.badge[data-status="current"]')).not.toBeNull();
        expect([...list.element.querySelectorAll('option')].map(o => o.value)).toEqual(['', 'main', 'fix/x']);
    });

    it('shows the newest search when an older one answers last', async () => {
        let answerFirst;
        const search = vi.fn()
            .mockReturnValueOnce(new Promise(resolve => answerFirst = resolve))
            .mockResolvedValueOnce(pageOf([summary('new')]));
        const list = new SessionList({search}, href);
        const first = list.load();
        await list.load();
        answerFirst(pageOf([summary('old')]));
        await first;
        expect(labels(list)).toEqual(['Session new']);
    });

    it('searches once typing pauses', async () => {
        vi.useFakeTimers();
        const search = vi.fn().mockResolvedValue(pageOf([]));
        const list = new SessionList({search}, href);
        const input = list.element.querySelector('input');
        input.value = 'log';
        input.dispatchEvent(new Event('input'));
        input.value = 'login';
        input.dispatchEvent(new Event('input'));
        expect(search).not.toHaveBeenCalled();
        await vi.advanceTimersByTimeAsync(SEARCH_DELAY_MS);
        expect(search).toHaveBeenCalledOnce();
        expect(search).toHaveBeenCalledWith({text: 'login', branch: ''}, 0);
    });

    it('appends the next page and hides Show more after the last', async () => {
        const search = vi.fn()
            .mockResolvedValueOnce(pageOf([summary('a')], {hasMore: true}))
            .mockResolvedValueOnce(pageOf([summary('b')]));
        const list = new SessionList({search}, href);
        await list.load();
        const more = list.element.querySelector('.button-quiet');
        expect(more.hidden).toBe(false);
        more.click();
        await vi.waitFor(() => expect(labels(list)).toEqual(['Session a', 'Session b']));
        expect(search).toHaveBeenLastCalledWith({text: '', branch: ''}, 1);
        expect(more.hidden).toBe(true);
    });

    it('says when the history cannot be read', async () => {
        const list = new SessionList({search: vi.fn().mockRejectedValue(new Error('offline'))}, href);
        await list.load();
        expect(list.element.querySelector('[role="alert"]').textContent).toMatch(/Could not load the history/);
    });
});

describe('SessionPage', () => {
    const href = path => '/app' + path;

    beforeEach(() => vi.spyOn(console, 'error').mockImplementation(() => {
    }));
    afterEach(() => vi.restoreAllMocks());

    const open = details => {
        details.open = true;
        details.dispatchEvent(new Event('toggle'));
    };

    const pageWith = (api, openChat = vi.fn()) =>
        new SessionPage({api: {resume: vi.fn(), ...api}, href, openChat});

    it('shows the session’s turns in order', async () => {
        const page = pageWith({session: vi.fn().mockResolvedValue(parseSessionDetail(detail())), turn: vi.fn()});
        await page.show('s1');
        expect(page.heading.textContent).toBe('Fix the login test');
        expect([...page.element.querySelectorAll('.turn-prompt')].map(p => p.textContent))
            .toEqual(['Why does it fail?', 'Apply the fix.']);
    });

    it('says when there is no such session', async () => {
        const page = pageWith({session: vi.fn().mockResolvedValue(null), turn: vi.fn()});
        await page.show('gone');
        expect(page.element.textContent).toContain('There is no such session');
    });

    it('loads a turn’s transcript once, when it is first opened', async () => {
        const turn = vi.fn().mockResolvedValue(parseTurnTranscript(transcript));
        const page = pageWith({session: vi.fn().mockResolvedValue(parseSessionDetail(detail())), turn});
        await page.show('s1');
        const second = page.element.querySelectorAll('details')[1];
        open(second);
        await vi.waitFor(() => expect(second.textContent).toContain('It reads the clock.'));
        expect(second.querySelector('.commit-hash').textContent).toBe('abcdef1');
        second.open = false;
        second.dispatchEvent(new Event('toggle'));
        open(second);
        expect(turn).toHaveBeenCalledOnce();
        expect(turn).toHaveBeenCalledWith('t2');
    });

    it('lets a turn that failed to load be opened again to retry', async () => {
        const turn = vi.fn().mockRejectedValueOnce(new Error('offline'))
            .mockResolvedValueOnce(parseTurnTranscript(transcript));
        const page = pageWith({session: vi.fn().mockResolvedValue(parseSessionDetail(detail())), turn});
        await page.show('s1');
        const first = page.element.querySelector('details');
        open(first);
        await vi.waitFor(() => expect(first.textContent).toContain('Could not load this turn'));
        open(first);
        await vi.waitFor(() => expect(first.textContent).toContain('It reads the clock.'));
    });

    const state = (overrides = {}) => ({
        project: 'p', version: '1', connected: false, agent: '', running: false, model: '', models: [],
        profiles: [{id: 'copilot', name: 'Copilot'}, {id: 'claude', name: 'Claude Code'}], ...overrides,
    });

    it('offers to resume the session with the agent that worked on it, then opens the chat', async () => {
        const resume = vi.fn().mockResolvedValue(undefined);
        const openChat = vi.fn();
        const page = pageWith({
            session: vi.fn().mockResolvedValue(parseSessionDetail(detail({current: false}))),
            turn: vi.fn(),
            resume,
        }, openChat);
        page.updateState(state());
        await page.show('s1');
        const card = page.element.querySelector('.resume-card');
        expect(card.hidden).toBe(false);
        expect(card.querySelector('select').value).toBe('claude');
        card.querySelector('form').dispatchEvent(new Event('submit', {cancelable: true}));
        await vi.waitFor(() => expect(openChat).toHaveBeenCalledOnce());
        expect(resume).toHaveBeenCalledWith('s1', 'claude');
    });

    it('says what went wrong when the session cannot be resumed', async () => {
        const page = pageWith({
            session: vi.fn().mockResolvedValue(parseSessionDetail(detail())),
            turn: vi.fn(),
            resume: vi.fn().mockRejectedValue(new Error('HTTP 409')),
        });
        page.updateState(state());
        await page.show('s1');
        const card = page.element.querySelector('.resume-card');
        card.querySelector('form').dispatchEvent(new Event('submit', {cancelable: true}));
        await vi.waitFor(() => expect(card.querySelector('[role="alert"]').textContent)
            .toMatch(/Could not resume this session/));
        expect(card.querySelector('button').disabled).toBe(false);
    });

    it('while an agent is connected, points to the chat instead of offering to resume', async () => {
        const page = pageWith({session: vi.fn().mockResolvedValue(parseSessionDetail(detail())), turn: vi.fn()});
        await page.show('s1');
        const card = page.element.querySelector('.resume-card');
        expect(card.hidden).toBe(true);
        page.updateState(state({connected: true}));
        expect(card.hidden).toBe(false);
        expect(card.querySelector('form').hidden).toBe(true);
        expect(card.querySelector('h2').textContent).toBe('Continued in Chat');
        expect(card.querySelector('a').hidden).toBe(false);
        expect(card.querySelector('a').getAttribute('href')).toBe('/app/chat');
        page.updateState(state({connected: false}));
        expect(card.querySelector('a').hidden).toBe(true);
        expect(card.querySelector('h2').textContent).toBe('Resume this session');
    });
});

describe('resuming a session', () => {
    it('is offered only while no agent is connected', () => {
        expect(resumeOffer(null, false)).toBe('hidden');
        expect(resumeOffer({connected: false}, true)).toBe('offer');
        expect(resumeOffer({connected: true}, true)).toBe('current');
        expect(resumeOffer({connected: true}, false)).toBe('busy');
    });

    it('preselects the agent that worked on the session, else the first one', () => {
        const profiles = [{id: 'a', name: 'Copilot'}, {id: 'b', name: 'Claude Code'}];
        expect(preferredProfile(profiles, 'Claude Code')).toBe('b');
        expect(preferredProfile(profiles, 'Junie')).toBe('a');
        expect(preferredProfile([], 'Junie')).toBe('');
    });

    it('posts the session and the agent to the IDE', async () => {
        const post = vi.fn().mockResolvedValue(undefined);
        await new HistoryApi({fetch: vi.fn(), onUnauthorized: vi.fn()}, post).resume('s1', 'claude');
        expect(post).toHaveBeenCalledWith('/api/v1/history/resume', {sessionId: 's1', profileId: 'claude'});
    });
});
