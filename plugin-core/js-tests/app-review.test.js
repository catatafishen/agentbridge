import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {
    changesPath,
    diffGaps,
    EMPTY_REVIEW,
    gapLabel,
    gapLines,
    numberLines,
    parseDiff,
    parseReview,
    revertChoices,
    reviewSummary,
} from '../chat-ui/src/app/review/model.ts';
import {ReviewStore} from '../chat-ui/src/app/review/ReviewStore.ts';
import {ReviewActions, runAction} from '../chat-ui/src/app/review/actions.ts';
import {ChangesList, splitPath} from '../chat-ui/src/app/review/ChangesList.ts';
import {FileReview} from '../chat-ui/src/app/review/FileReview.ts';
import {renderDiff} from '../chat-ui/src/app/review/renderDiff.ts';
import {matchRoute} from '../chat-ui/src/app/router.ts';
import {ROUTES} from '../chat-ui/src/app/context.ts';

const file = (path, overrides = {}) => ({
    path, status: 'modified', approved: false, linesAdded: 2, linesRemoved: 1, lastEdited: 1000, ...overrides,
});
const diffOf = (path, overrides = {}) => ({
    ...file(path), hunks: [{oldStart: 4, newStart: 4, lines: [' a', '-b', '+B', ' c']}],
    truncated: false, tooLarge: false, oldLineCount: 20, newLineCount: 20, ...overrides,
});
/** A file of `count` lines named "line N", the change at line 5 as in diffOf. */
const wholeOf = (path, count = 20) => diffOf(path, {
    hunks: [{
        oldStart: 1, newStart: 1,
        lines: Array.from({length: count}, (_, i) => i === 4 ? '-b' : ' line ' + (i + 1))
            .flatMap(line => line === '-b' ? ['-b', '+B'] : [line]),
    }],
});

function jsonResponse(status, body) {
    return {status, ok: status >= 200 && status < 300, json: async () => body};
}

describe('parsing the review', () => {
    it('reads the changed files and whether a git operation waits', () => {
        const review = parseReview({items: [file('src/A.java', {status: 'added'})], gateActive: true, seq: 3});
        expect(review).toEqual({items: [file('src/A.java', {status: 'added'})], gateActive: true});
    });

    it('rejects an unknown status, a negative count and a missing gate flag', () => {
        expect(() => parseReview({
            items: [file('a', {status: 'renamed'})],
            gateActive: false
        })).toThrow(/Malformed changed file/);
        expect(() => parseReview({
            items: [file('a', {linesAdded: -1})],
            gateActive: false
        })).toThrow(/Malformed changed file/);
        expect(() => parseReview({items: []})).toThrow(/Malformed review/);
    });

    it('reads a diff and rejects a line without its marker', () => {
        expect(parseDiff(diffOf('a')).hunks[0].lines).toEqual([' a', '-b', '+B', ' c']);
        expect(() => parseDiff(diffOf('a', {hunks: [{oldStart: 1, newStart: 1, lines: ['x']}]})))
            .toThrow(/Malformed diff hunk/);
        expect(() => parseDiff({...file('a'), hunks: []})).toThrow(/Malformed diff/);
    });

    it('needs the line counts of both sides', () => {
        expect(parseDiff(diffOf('a', {oldLineCount: 7, newLineCount: 8}))).toMatchObject({
            oldLineCount: 7,
            newLineCount: 8
        });
        expect(() => parseDiff(diffOf('a', {oldLineCount: undefined}))).toThrow(/Malformed diff/);
        expect(() => parseDiff(diffOf('a', {newLineCount: -1}))).toThrow(/Malformed diff/);
    });
});

describe('gaps between hunks', () => {
    it('counts the unchanged lines before, between and after the hunks', () => {
        const diff = diffOf('a', {
            oldLineCount: 40,
            hunks: [
                {oldStart: 4, newStart: 4, lines: [' a', '-b', '+B', ' c']},
                {oldStart: 20, newStart: 20, lines: [' x', '+y', ' z']},
            ],
        });
        expect(diffGaps(diff)).toEqual([
            {oldStart: 1, count: 3},
            {oldStart: 7, count: 13},
            {oldStart: 22, count: 19},
        ]);
    });

    it('has empty gaps at a hunk that starts or ends the file', () => {
        const diff = diffOf('a', {
            oldLineCount: 4,
            hunks: [{oldStart: 1, newStart: 1, lines: [' a', '-b', ' c', ' d']}]
        });
        expect(diffGaps(diff).map(g => g.count)).toEqual([0, 0]);
    });

    it('has no gaps in a file the agent created', () => {
        const diff = diffOf('a', {
            oldLineCount: 0,
            newLineCount: 2,
            hunks: [{oldStart: 1, newStart: 1, lines: ['+a', '+b']}]
        });
        expect(diffGaps(diff).map(g => g.count)).toEqual([0, 0]);
    });

    it('leaves out the end of a truncated diff, whose last hunk is cut short', () => {
        expect(diffGaps(diffOf('a', {truncated: true}))).toEqual([{oldStart: 1, count: 3}]);
    });

    it('takes a gap’s lines from the whole file, numbered on both sides', () => {
        const lines = gapLines(wholeOf('a'), {oldStart: 7, count: 3});
        expect(lines.map(l => [l.oldLine, l.newLine, l.text])).toEqual([
            [7, 7, 'line 7'], [8, 8, 'line 8'], [9, 9, 'line 9'],
        ]);
    });

    it('returns fewer lines when the whole file was cut short', () => {
        expect(gapLines(wholeOf('a', 10), {oldStart: 7, count: 10})).toHaveLength(4);
    });

    it('names the lines a gap stands for', () => {
        expect(gapLabel({oldStart: 5, count: 12})).toBe('Show 12 unchanged lines (5–16)');
        expect(gapLabel({oldStart: 3, count: 1})).toBe('Show unchanged line 3');
    });
});

describe('renderDiff', () => {
    beforeEach(() => vi.spyOn(console, 'error').mockImplementation(() => {
    }));
    afterEach(() => vi.restoreAllMocks());

    const texts = node => [...node.querySelectorAll('.diff-text')].map(t => t.textContent);

    it('puts a gap button before and after the hunk that fills in from the whole file', async () => {
        const wholeFile = vi.fn(async () => wholeOf('a'));
        const node = renderDiff(diffOf('a'), {wholeFile});
        document.body.append(node);
        const gaps = [...node.querySelectorAll('button.diff-gap')];
        expect(gaps.map(b => b.textContent)).toEqual(['Show 3 unchanged lines (1–3)', 'Show 14 unchanged lines (7–20)']);
        gaps[0].click();
        await vi.waitFor(() => expect(node.querySelectorAll('button.diff-gap')).toHaveLength(1));
        expect(texts(node).slice(0, 4)).toEqual([' line 1', ' line 2', ' line 3', ' a']);
        expect(document.activeElement).toBe(node.querySelector('.diff'));
        node.remove();
    });

    it('keeps the gap to try again when the whole file cannot be loaded', async () => {
        const wholeFile = vi.fn().mockRejectedValueOnce(new Error('offline')).mockResolvedValue(wholeOf('a'));
        const node = renderDiff(diffOf('a'), {wholeFile});
        const gap = node.querySelector('button.diff-gap');
        gap.click();
        await vi.waitFor(() => expect(gap.textContent).toContain('try again'));
        expect(gap.disabled).toBe(false);
        gap.click();
        await vi.waitFor(() => expect(gap.isConnected).toBe(false));
    });

    it('draws the whole file without hunk headers or gaps', () => {
        const node = renderDiff(wholeOf('a', 6), {whole: true});
        expect(node.querySelector('.diff-hunk')).toBeNull();
        expect(node.querySelector('.diff-gap')).toBeNull();
        expect(texts(node)).toHaveLength(7);
    });

    it('labels each hunk by its line without a whole file to fill gaps from', () => {
        expect(renderDiff(diffOf('a')).querySelector('.diff-hunk').textContent).toBe('Line 4');
    });
});

describe('numbering diff lines', () => {
    it('counts old and new lines separately, leaving the side a line is missing from empty', () => {
        const lines = numberLines({oldStart: 4, newStart: 4, lines: [' a', '-b', '+B', '+C', ' c']});
        expect(lines.map(l => [l.kind, l.oldLine, l.newLine, l.text])).toEqual([
            ['context', 4, 4, 'a'],
            ['removed', 5, null, 'b'],
            ['added', null, 5, 'B'],
            ['added', null, 6, 'C'],
            ['context', 6, 7, 'c'],
        ]);
    });
});

describe('revert choices', () => {
    it('is a plain revert while nothing waits for the review', () => {
        expect(revertChoices(false).map(c => c.mode)).toEqual(['revert']);
    });

    it('offers to queue the revert or send it now while a git operation waits', () => {
        expect(revertChoices(true).map(c => c.mode)).toEqual(['continue', 'send-now']);
    });
});

describe('a file’s address', () => {
    it('keeps the folders as path segments and survives the router’s decoding', () => {
        const path = 'src/my dir/Ä#1.java';
        const appPath = changesPath(path);
        expect(appPath).toBe('/changes/src/my%20dir/%C3%84%231.java');
        expect(matchRoute(appPath, ROUTES).rest.join('/')).toBe(path);
    });

    it('splits off the file name', () => {
        expect(splitPath('src/main/App.java')).toEqual({name: 'App.java', folder: 'src/main'});
        expect(splitPath('README.md')).toEqual({name: 'README.md', folder: ''});
    });
});

describe('review summary', () => {
    it('counts what is left to review', () => {
        expect(reviewSummary([])).toBe('No changes to review');
        expect(reviewSummary([file('a')])).toBe('1 file to review');
        expect(reviewSummary([file('a'), file('b', {approved: true}), file('c')])).toBe('2 files to review of 3');
        expect(reviewSummary([file('a', {approved: true}), file('b', {approved: true})]))
            .toBe('2 files changed, all approved');
    });
});

describe('ReviewStore', () => {
    let handler;
    let sync;
    let responses;
    let onUnauthorized;
    let store;

    const snapshot = (seq, ...items) => Promise.resolve(jsonResponse(200, {items, gateActive: false, seq}));

    beforeEach(() => {
        responses = [];
        onUnauthorized = vi.fn();
        vi.spyOn(console, 'error').mockImplementation(() => {
        });
        store = new ReviewStore({
            fetch: vi.fn(() => responses.shift()),
            events: {
                on: (type, listener) => {
                    expect(type).toBe('review');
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

    it('is empty and not loaded until the first snapshot arrives', () => {
        const listener = vi.fn();
        store.subscribe(listener);
        expect(listener).toHaveBeenCalledWith(EMPTY_REVIEW, false);
    });

    it('loads the list when the stream starts from a snapshot', async () => {
        responses.push(snapshot(3, file('a')));
        sync();
        await vi.waitFor(() => expect(store.get().items).toHaveLength(1));
    });

    it('takes a newer event whole and ignores one the snapshot already includes', async () => {
        responses.push(snapshot(5, file('a')));
        await store.load();
        handler({items: [], gateActive: false}, 5);
        expect(store.get().items).toHaveLength(1);
        handler({items: [file('a'), file('b')], gateActive: true}, 6);
        expect(store.get().items).toHaveLength(2);
        expect(store.get().gateActive).toBe(true);
    });

    it('keeps an event that arrived while a snapshot older than it was loading', async () => {
        let deliver;
        responses.push(new Promise(resolve => deliver = resolve));
        const loading = store.load();
        handler({items: [file('new')], gateActive: false}, 9);
        deliver(jsonResponse(200, {items: [file('old')], gateActive: false, seq: 7}));
        await loading;
        expect(store.get().items.map(i => i.path)).toEqual(['new']);
    });

    it('reloads when an event cannot be read', async () => {
        responses.push(snapshot(1), snapshot(4, file('a')));
        await store.load();
        handler({items: 'nope'}, 2);
        await vi.waitFor(() => expect(store.get().items).toHaveLength(1));
    });

    it('fetches a diff by its encoded path, and has none for a file that left the review', async () => {
        responses.push(Promise.resolve(jsonResponse(200, diffOf('src/a b.java'))), Promise.resolve(jsonResponse(404, {})));
        expect((await store.diff('src/a b.java')).hunks).toHaveLength(1);
        expect(store.deps.fetch).toHaveBeenCalledWith('/api/v1/review/diff?path=src%2Fa%20b.java');
        expect(await store.diff('gone.java')).toBeNull();
    });

    it('asks for the whole file with all context', async () => {
        responses.push(Promise.resolve(jsonResponse(200, wholeOf('a.java'))));
        await store.diff('a.java', true);
        expect(store.deps.fetch).toHaveBeenCalledWith('/api/v1/review/diff?path=a.java&context=all');
    });

    it('goes to the pairing page when the device is no longer recognised', async () => {
        responses.push(Promise.resolve(jsonResponse(401, {})));
        await store.load();
        expect(onUnauthorized).toHaveBeenCalledOnce();
        expect(store.get()).toBe(EMPTY_REVIEW);
    });
});

describe('ReviewActions', () => {
    it('sends a trimmed reason, and none when it is blank', async () => {
        const post = vi.fn(async () => {
        });
        const actions = new ReviewActions(post);
        await actions.revert('a.java', '  use a map  ', 'continue');
        await actions.revert('a.java', '   ', 'revert');
        expect(post.mock.calls).toEqual([
            ['/api/v1/review/revert', {path: 'a.java', reason: 'use a map', mode: 'continue'}],
            ['/api/v1/review/revert', {path: 'a.java', mode: 'revert'}],
        ]);
    });
});

describe('runAction', () => {
    beforeEach(() => vi.spyOn(console, 'error').mockImplementation(() => {
    }));
    afterEach(() => vi.restoreAllMocks());

    it('disables the buttons while it runs and says what failed', async () => {
        const button = document.createElement('button');
        const shown = [];
        let fail;
        const running = runAction([button], () => new Promise((_, reject) => fail = reject), 'It broke.',
            message => shown.push(message));
        expect(button.disabled).toBe(true);
        fail(new Error('HTTP 500'));
        expect(await running).toBe(false);
        expect(button.disabled).toBe(false);
        expect(shown).toEqual([null, 'It broke.']);
    });
});

describe('ChangesList', () => {
    const href = appPath => '/app' + appPath;

    it('links every file to its diff, with its counts and state', () => {
        const list = new ChangesList(new ReviewActions(vi.fn()), href);
        list.update({
            items: [file('src/A.java'), file('B.md', {approved: true, status: 'added'})],
            gateActive: false
        }, true);
        const links = [...list.element.querySelectorAll('a.change-link')];
        expect(links.map(a => a.getAttribute('href'))).toEqual(['/app/changes/src/A.java', '/app/changes/B.md']);
        expect(links[0].textContent).toContain('2 lines added, 1 line removed');
        expect(links[1].textContent).toContain('Approved');
        expect(list.linkTo('B.md')).toBe(links[1]);
    });

    it('offers to approve all only while something is pending, and says when nothing changed', () => {
        const list = new ChangesList(new ReviewActions(vi.fn()), href);
        const approveAll = [...list.element.querySelectorAll('button')].find(b => b.textContent === 'Approve all');
        const empty = [...list.element.querySelectorAll('.notice')].find(n => n.textContent.includes('not changed'));
        list.update({items: [file('a', {approved: true})], gateActive: false}, true);
        expect(approveAll.hidden).toBe(true);
        list.update({items: [file('a')], gateActive: false}, true);
        expect(approveAll.hidden).toBe(false);
        expect(empty.hidden).toBe(true);
        list.update(EMPTY_REVIEW, true);
        expect(empty.hidden).toBe(false);
    });

    it('shows that a git operation waits for the review', () => {
        const list = new ChangesList(new ReviewActions(vi.fn()), href);
        list.update({items: [file('a')], gateActive: true}, true);
        expect(list.element.querySelector('.gate-notice').hidden).toBe(false);
    });
});

describe('FileReview', () => {
    let post;
    let loadDiff;
    let back;
    let view;

    const buttons = () => [...view.element.querySelectorAll('button')].filter(b => !b.closest('[hidden]'));
    const button = label => buttons().find(b => b.textContent === label);

    beforeEach(() => {
        post = vi.fn(async () => {
        });
        loadDiff = vi.fn(async (path, whole) => whole ? wholeOf(path) : diffOf(path));
        back = vi.fn();
        view = new FileReview({actions: new ReviewActions(post), loadDiff, href: p => '/app' + p, back});
        document.body.append(view.element);
    });

    afterEach(() => view.element.remove());

    it('loads the diff once per edit of the file', async () => {
        view.show('src/A.java', file('src/A.java'), true, false);
        view.show('src/A.java', file('src/A.java', {approved: true}), true, false);
        await vi.waitFor(() => expect(view.element.querySelector('.diff')).not.toBeNull());
        expect(loadDiff).toHaveBeenCalledOnce();
        view.show('src/A.java', file('src/A.java', {lastEdited: 2000}), true, false);
        expect(loadDiff).toHaveBeenCalledTimes(2);
    });

    it('switches to the whole file and back, fetching it once for the switch and the gaps', async () => {
        view.show('a.java', file('a.java'), true, false);
        await vi.waitFor(() => expect(view.element.querySelector('.diff-gap')).not.toBeNull());
        const toggle = button('Whole file');
        toggle.click();
        await vi.waitFor(() => expect(view.element.querySelector('.diff-gap')).toBeNull());
        expect(toggle.getAttribute('aria-pressed')).toBe('true');
        expect(view.element.querySelectorAll('.diff-line')).toHaveLength(21);
        toggle.click();
        await vi.waitFor(() => expect(view.element.querySelector('.diff-gap')).not.toBeNull());
        view.element.querySelector('.diff-gap').click();
        await vi.waitFor(() => expect(view.element.querySelectorAll('.diff-gap')).toHaveLength(1));
        expect(loadDiff.mock.calls.filter(([, whole]) => whole)).toHaveLength(1);
    });

    it('approves a pending file and undoes the approval of an approved one', async () => {
        view.show('a.java', file('a.java'), true, false);
        button('Approve').click();
        // The button stays disabled until the IDE has accepted the request.
        await vi.waitFor(() => expect(button('Approve').disabled).toBe(false));
        view.show('a.java', file('a.java', {approved: true}), true, false);
        button('Undo approval').click();
        await vi.waitFor(() => expect(post).toHaveBeenCalledTimes(2));
        expect(post.mock.calls.map(c => c[0])).toEqual(['/api/v1/review/approve', '/api/v1/review/unapprove']);
    });

    it('reverts with the reason typed and goes back to the list', async () => {
        view.show('a.java', file('a.java'), true, false);
        button('Revert…').click();
        view.element.querySelector('textarea').value = 'Keep the old name';
        button('Revert').click();
        await vi.waitFor(() => expect(back).toHaveBeenCalledOnce());
        expect(post).toHaveBeenCalledWith('/api/v1/review/revert',
            {path: 'a.java', reason: 'Keep the old name', mode: 'revert'});
    });

    it('offers the gate’s choices while a git operation waits', () => {
        view.show('a.java', file('a.java'), true, true);
        button('Revert…').click();
        expect(buttons().map(b => b.textContent)).toEqual(
            ['Approve', 'Revert and keep reviewing', 'Revert and send to agent now', 'Cancel', 'Whole file']);
    });

    it('says so when the file is no longer among the changes', () => {
        view.show('gone.java', undefined, true, false);
        expect(view.element.querySelector('.notice:not([hidden])').textContent).toContain('no longer among');
        expect(loadDiff).not.toHaveBeenCalled();
    });

    it('does not keep a half-written reason for another file', () => {
        view.show('a.java', file('a.java'), true, false);
        button('Revert…').click();
        view.element.querySelector('textarea').value = 'draft';
        view.show('b.java', file('b.java'), true, false);
        expect(view.element.querySelector('textarea').value).toBe('');
        expect(view.element.querySelector('.revert-form').hidden).toBe(true);
    });
});

describe('renderDiff', () => {
    it('keeps each line’s marker and numbers', () => {
        const element = renderDiff(diffOf('a.java'));
        const lines = [...element.querySelectorAll('.diff-line')];
        expect(lines.map(l => l.querySelector('.diff-text').textContent)).toEqual([' a', '-b', '+B', ' c']);
        expect(lines[2].dataset.kind).toBe('added');
        expect(element.querySelector('.diff').getAttribute('tabindex')).toBe('0');
    });

    it('says when the diff is cut short, too large or empty', () => {
        expect(renderDiff(diffOf('a', {truncated: true})).textContent).toContain('longer than shown');
        expect(renderDiff(diffOf('a', {tooLarge: true})).textContent).toContain('too large');
        expect(renderDiff(diffOf('a', {hunks: []})).textContent).toContain('the same as before');
    });
});
