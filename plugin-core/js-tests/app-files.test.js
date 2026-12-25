import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {breadcrumbs, FileReferences, folderOf, parseListing, parseSearch,} from '../chat-ui/src/app/files/model.ts';
import {FilesApi} from '../chat-ui/src/app/files/FilesApi.ts';
import {FileExplorer, SEARCH_DELAY_MS} from '../chat-ui/src/app/files/FileExplorer.ts';
import {Composer} from '../chat-ui/src/app/chat/Composer.ts';
import {ChatActions} from '../chat-ui/src/app/chat/actions.ts';
import {HttpError} from '../chat-ui/src/app/http.ts';

const entry = (path, directory = false) => ({name: path.slice(path.lastIndexOf('/') + 1), path, directory});
const listing = (dir, entries, overrides = {}) => ({root: 'demo', dir, entries, truncated: false, ...overrides});
const NO_COMMANDS = {list: () => Promise.resolve([])};
const NO_UPLOADS = {upload: () => Promise.reject(new Error('no uploads in this test'))};

function jsonResponse(status, body) {
    return {status, ok: status >= 200 && status < 300, json: async () => body};
}

describe('file model', () => {
    it('reads a folder and a search, and refuses a malformed entry', () => {
        expect(parseListing(listing('src', [entry('src/A.java')])).entries[0].name).toBe('A.java');
        expect(parseSearch({query: 'a', results: [entry('a.md')]}).results).toHaveLength(1);
        expect(() => parseListing(listing('', [{name: 'x', path: 'x'}]))).toThrow(/Malformed file entry/);
        expect(() => parseListing({root: 'demo', dir: '', entries: []})).toThrow(/Malformed folder listing/);
    });

    it('leads from the project folder down to the open one', () => {
        expect(breadcrumbs('demo', '')).toEqual([{label: 'demo', path: ''}]);
        expect(breadcrumbs('demo', 'src/main')).toEqual([
            {label: 'demo', path: ''}, {label: 'src', path: 'src'}, {label: 'main', path: 'src/main'},
        ]);
    });

    it('names the folder a file is in', () => {
        expect(folderOf('src/main/A.java')).toBe('src/main');
        expect(folderOf('README.md')).toBe('');
    });

    it('keeps references in the order picked, each once, and tells its listeners', () => {
        const references = new FileReferences();
        const seen = [];
        references.subscribe(paths => seen.push([...paths]));
        references.set('b', true);
        references.set('a', true);
        references.set('b', true);
        references.set('b', false);
        references.clear();
        references.clear();
        expect(seen).toEqual([[], ['b'], ['b', 'a'], ['a'], []]);
    });
});

describe('FilesApi', () => {
    it('asks for a folder by its encoded path and has none for one that is gone', async () => {
        const fetch = vi.fn()
            .mockResolvedValueOnce(jsonResponse(200, listing('my dir', [])))
            .mockResolvedValueOnce(jsonResponse(404, {}));
        const api = new FilesApi({fetch, onUnauthorized: vi.fn()});
        expect((await api.list('my dir')).dir).toBe('my dir');
        expect(fetch).toHaveBeenCalledWith('/api/v1/files?dir=my%20dir');
        expect(await api.list('gone')).toBeNull();
    });

    it('passes on why the IDE cannot search', async () => {
        const fetch = vi.fn().mockResolvedValue(jsonResponse(503, {error: 'The IDE is indexing the project.'}));
        const api = new FilesApi({fetch, onUnauthorized: vi.fn()});
        await expect(api.search('a b')).rejects.toMatchObject({
            status: 503,
            reason: 'The IDE is indexing the project.'
        });
        expect(fetch).toHaveBeenCalledWith('/api/v1/files/search?q=a%20b');
    });
});

describe('FileExplorer', () => {
    let api;
    let references;
    let done;
    let explorer;

    const rows = () => [...explorer.element.querySelectorAll('.file-row')].map(row => row.textContent);
    const status = () => explorer.element.querySelector('[role="status"]').textContent;

    beforeEach(() => {
        vi.spyOn(console, 'error').mockImplementation(() => {
        });
        api = {
            list: vi.fn(async dir => dir === ''
                ? listing('', [entry('src', true), entry('README.md')])
                : listing(dir, [entry(dir + '/Main.java')])),
            search: vi.fn(async query => ({query, results: [entry('src/Main.java')]})),
        };
        references = new FileReferences();
        done = vi.fn();
        explorer = new FileExplorer({api, references, done});
        document.body.replaceChildren(explorer.element);
    });

    afterEach(() => {
        vi.useRealTimers();
        vi.restoreAllMocks();
    });

    it('lists the project folder once and opens a folder from its row', async () => {
        explorer.show();
        explorer.show();
        await vi.waitFor(() => expect(rows()).toEqual(['src', 'README.md']));
        expect(api.list).toHaveBeenCalledOnce();
        explorer.element.querySelector('button.file-row').click();
        await vi.waitFor(() => expect(rows()).toEqual(['Main.java']));
        expect([...explorer.element.querySelectorAll('.crumb')].map(c => c.textContent)).toEqual(['demo', 'src']);
        expect(document.activeElement).toBe(explorer.element.querySelector('input[type="checkbox"]'));
    });

    it('references a file when its box is ticked, and counts them on Done', async () => {
        explorer.show();
        await vi.waitFor(() => expect(rows()).toHaveLength(2));
        const box = explorer.element.querySelector('input[type="checkbox"]');
        box.click();
        expect(references.list()).toEqual(['README.md']);
        const doneButton = [...explorer.element.querySelectorAll('button')].find(b => b.textContent.startsWith('Done'));
        expect(doneButton.textContent).toBe('Done (1 referenced)');
        references.set('README.md', false);
        expect(box.checked).toBe(false);
        doneButton.click();
        expect(done).toHaveBeenCalledOnce();
    });

    it('searches once typing pauses, showing where each file is, and goes back to the folder when cleared', async () => {
        vi.useFakeTimers();
        explorer.show();
        await vi.waitFor(() => expect(rows()).toHaveLength(2));
        const search = explorer.element.querySelector('input[type="search"]');
        search.value = 'ma';
        search.dispatchEvent(new Event('input'));
        search.value = 'main';
        search.dispatchEvent(new Event('input'));
        await vi.advanceTimersByTimeAsync(SEARCH_DELAY_MS);
        expect(api.search.mock.calls).toEqual([['main']]);
        expect(rows()).toEqual(['Main.javasrc']);
        expect(status()).toBe('1 file match “main”.');
        expect(explorer.element.querySelector('nav').hidden).toBe(true);
        search.value = '';
        search.dispatchEvent(new Event('input'));
        await vi.advanceTimersByTimeAsync(SEARCH_DELAY_MS);
        expect(rows()).toEqual(['src', 'README.md']);
    });

    it('says why a search failed in the IDE’s words', async () => {
        vi.useFakeTimers();
        api.search = vi.fn(() => Promise.reject(new HttpError('/x', 503, 'The IDE is indexing the project.')));
        const search = explorer.element.querySelector('input[type="search"]');
        search.value = 'a';
        search.dispatchEvent(new Event('input'));
        await vi.advanceTimersByTimeAsync(SEARCH_DELAY_MS);
        expect(status()).toBe('The IDE is indexing the project.');
    });

    it('goes back to the project folder when the open one is gone', async () => {
        api.list = vi.fn(async dir => dir === '' ? listing('', [entry('a.md')]) : null);
        explorer.show();
        await vi.waitFor(() => expect(rows()).toEqual(['a.md']));
        api.list.mockClear();
        explorer['open']('gone');
        await vi.waitFor(() => expect(api.list.mock.calls).toEqual([['gone'], ['']]));
    });
});

describe('Composer with referenced files', () => {
    beforeEach(() => vi.spyOn(console, 'error').mockImplementation(() => {
    }));
    afterEach(() => vi.restoreAllMocks());

    function setUp(post = vi.fn(() => Promise.resolve())) {
        const references = new FileReferences();
        const open = vi.fn();
        const composer = new Composer(new ChatActions(post), NO_COMMANDS, NO_UPLOADS, {references, open});
        document.body.replaceChildren(composer.element);
        composer.update({running: false, questionOpen: false});
        const input = composer.element.querySelector('textarea');
        const button = composer.element.querySelector('button[title="Reference project files"]');
        return {post, references, open, composer, input, button};
    }

    it('opens the explorer and shows each referenced file with a way to remove it', () => {
        const {references, open, composer, button} = setUp();
        button.click();
        expect(open).toHaveBeenCalledOnce();
        references.set('src/Main.java', true);
        const list = composer.element.querySelector('[aria-label="Referenced project files"]');
        expect(list.hidden).toBe(false);
        expect(list.textContent).toContain('Main.java');
        list.querySelector('button[aria-label="Remove Main.java"]').click();
        expect(references.list()).toEqual([]);
        expect(list.hidden).toBe(true);
    });

    it('sends the referenced files with a new prompt and forgets them once sent', async () => {
        const {post, references, composer, input} = setUp();
        references.set('README.md', true);
        input.value = 'read this';
        composer.element.requestSubmit();
        await vi.waitFor(() => expect(post).toHaveBeenCalledWith('/prompt', {text: 'read this', files: ['README.md']}));
        await vi.waitFor(() => expect(references.list()).toEqual([]));
    });

    it('keeps the references when the IDE refuses one, saying which', async () => {
        const post = vi.fn(() => Promise.reject(new HttpError('/prompt', 404, 'gone.md is not a file of the project any more.')));
        const {references, composer, input} = setUp(post);
        references.set('gone.md', true);
        input.value = 'x';
        composer.element.requestSubmit();
        await vi.waitFor(() => expect(composer.element.querySelector('[role="alert"]').textContent).toContain('gone.md'));
        expect(references.list()).toEqual(['gone.md']);
    });

    it('hides the references while a turn runs, as steering takes text alone', async () => {
        const {post, references, composer, input, button} = setUp();
        references.set('README.md', true);
        composer.update({running: true, questionOpen: false});
        expect(button.hidden).toBe(true);
        input.value = 'faster';
        composer.element.requestSubmit();
        await vi.waitFor(() => expect(post).toHaveBeenCalledWith('/nudge', {text: 'faster'}));
        expect(references.list()).toEqual(['README.md']);
    });
});
