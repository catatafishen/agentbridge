import {el} from '../dom';
import {HttpError} from '../http';
import {icon} from '../icons';
import type {FilesApi} from './FilesApi';
import {breadcrumbs, type FileEntry, type FileReferences, type FolderListing, folderOf} from './model';

/** How long typing pauses before the search runs, so every key press does not ask the IDE. */
export const SEARCH_DELAY_MS = 250;

export interface FileExplorerDeps {
    readonly api: Pick<FilesApi, 'list' | 'search'>;
    readonly references: FileReferences;
    /** Goes back to the message box. */
    readonly done: () => void;
}

/**
 * The project's folders and files, browsed or searched by name, each file with a checkbox that
 * references it in the next prompt.
 */
export class FileExplorer {
    readonly heading = el('h1', {id: 'files-title', tabindex: '-1'}, 'Reference files');
    private readonly doneButton = el('button', {type: 'button', class: 'button'}, 'Done');
    private readonly search = el('input', {
        id: 'files-search', class: 'text-input', type: 'search', autocomplete: 'off', spellcheck: 'false',
        placeholder: 'File name',
    });
    private readonly crumbs = el('ol', {class: 'crumbs'});
    private readonly crumbNav = el('nav', {'aria-label': 'Folder'}, this.crumbs);
    private readonly status = el('p', {class: 'detail-note', role: 'status'});
    private readonly list = el('ul', {class: 'explorer-list', 'aria-labelledby': 'files-title'});
    readonly element: HTMLElement;

    private dir = '';
    private listing: FolderListing | null = null;
    private request = 0;
    /** A folder is being listed, so showing the explorer again does not ask for it twice. */
    private loading = false;
    private searchTimer: ReturnType<typeof setTimeout> | null = null;

    constructor(private readonly deps: FileExplorerDeps) {
        this.element = el('section', {class: 'view file-explorer', 'aria-labelledby': 'files-title'},
            el('div', {class: 'explorer-head'}, this.heading, this.doneButton),
            el('p', {class: 'detail-note'},
                'The files you tick go with your next message, as whole files, like Add File in the IDE.'),
            el('div', {class: 'field'}, el('label', {for: 'files-search'}, 'Search files'), this.search),
            this.crumbNav, this.status, this.list);
        this.doneButton.addEventListener('click', () => deps.done());
        this.search.addEventListener('input', () => this.scheduleSearch());
        deps.references.subscribe(paths => {
            this.doneButton.textContent = paths.length === 0 ? 'Done' : `Done (${paths.length} referenced)`;
            for (const box of this.list.querySelectorAll<HTMLInputElement>('input[type="checkbox"]')) {
                box.checked = paths.includes(box.value);
            }
        });
    }

    /** Called when the explorer is shown: loads the folder the first time. */
    show(): void {
        if (!this.listing && !this.loading && this.search.value.trim() === '') void this.open(this.dir);
    }

    private scheduleSearch(): void {
        if (this.searchTimer !== null) clearTimeout(this.searchTimer);
        this.searchTimer = setTimeout(() => {
            this.searchTimer = null;
            const query = this.search.value.trim();
            if (query === '') void this.open(this.dir);
            else void this.runSearch(query);
        }, SEARCH_DELAY_MS);
    }

    private async open(dir: string): Promise<void> {
        const request = ++this.request;
        this.status.textContent = 'Loading…';
        this.loading = true;
        try {
            const listing = await this.deps.api.list(dir);
            if (request !== this.request) return;
            if (!listing) {
                // Deleted or excluded since it was listed: start again from the top.
                this.status.textContent = 'That folder is no longer in the project.';
                if (dir !== '') void this.open('');
                return;
            }
            this.dir = listing.dir;
            this.listing = listing;
            this.crumbNav.hidden = false;
            this.renderCrumbs(listing);
            this.renderEntries(listing.entries, false);
            this.status.textContent = statusOf(listing);
        } catch (cause) {
            if (request === this.request) this.failed('Could not list the folder.', cause);
        } finally {
            if (request === this.request) this.loading = false;
        }
    }

    private async runSearch(query: string): Promise<void> {
        const request = ++this.request;
        this.status.textContent = 'Searching…';
        try {
            const found = await this.deps.api.search(query);
            if (request !== this.request) return;
            this.crumbNav.hidden = true;
            this.renderEntries(found.results, true);
            this.status.textContent = found.results.length === 0
                ? `No file name matches “${query}”.`
                : `${found.results.length === 1 ? '1 file' : found.results.length + ' files'} match “${query}”.`;
        } catch (cause) {
            if (request === this.request) this.failed('Could not search the files.', cause);
        }
    }

    private failed(message: string, cause: unknown): void {
        console.error('[AgentBridge] ' + message, cause);
        this.status.textContent = cause instanceof HttpError && cause.reason
            ? cause.reason
            : message + ' Check the connection and try again.';
    }

    private renderCrumbs(listing: FolderListing): void {
        const trail = breadcrumbs(listing.root, listing.dir);
        this.crumbs.replaceChildren(...trail.map((crumb, i) => {
            if (i === trail.length - 1) {
                return el('li', {}, el('span', {class: 'crumb', 'aria-current': 'location'}, crumb.label));
            }
            const button = el('button', {type: 'button', class: 'crumb'}, crumb.label);
            button.addEventListener('click', () => void this.openAndFocus(crumb.path));
            return el('li', {}, button);
        }));
    }

    private renderEntries(entries: readonly FileEntry[], showFolders: boolean): void {
        this.list.replaceChildren(...entries.map(entry => el('li', {},
            entry.directory ? this.folderRow(entry) : this.fileRow(entry, showFolders))));
    }

    private folderRow(entry: FileEntry): HTMLElement {
        const button = el('button', {type: 'button', class: 'file-row'},
            icon('folder'), el('span', {class: 'file-name'}, entry.name));
        button.addEventListener('click', () => void this.openAndFocus(entry.path));
        return button;
    }

    private fileRow(entry: FileEntry, showFolder: boolean): HTMLElement {
        const box = el('input', {type: 'checkbox', value: entry.path});
        box.checked = this.deps.references.has(entry.path);
        box.addEventListener('change', () => this.deps.references.set(entry.path, box.checked));
        const folder = folderOf(entry.path);
        return el('label', {class: 'file-row'}, box, icon('file'),
            el('span', {class: 'file-text'},
                el('span', {class: 'file-name'}, entry.name),
                showFolder && folder !== '' && el('span', {class: 'file-folder'}, folder)));
    }

    /** Opens a folder and keeps the keyboard on the list rather than on a button that is gone. */
    private async openAndFocus(dir: string): Promise<void> {
        await this.open(dir);
        const first = this.list.querySelector<HTMLElement>('button, input');
        (first ?? this.heading).focus();
    }
}

function statusOf(listing: FolderListing): string {
    if (listing.entries.length === 0) return 'This folder is empty.';
    return listing.truncated ? `Only the first ${listing.entries.length} entries are shown. Search to find the rest.` : '';
}
