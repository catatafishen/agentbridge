/**
 * The project's files as `GET /api/v1/files` and `GET /api/v1/files/search` send them
 * (WebFileRoutes.java), and the files referenced in the next prompt. Paths are project-relative
 * with `/`; `''` is the project's own folder.
 */

export interface FileEntry {
    readonly name: string;
    readonly path: string;
    readonly directory: boolean;
}

export interface FolderListing {
    /** The name the project's folder is shown by. */
    readonly root: string;
    readonly dir: string;
    /** Folders first, then files, each by name. */
    readonly entries: readonly FileEntry[];
    /** The folder has more entries than were sent. */
    readonly truncated: boolean;
}

export interface FileSearch {
    readonly query: string;
    readonly results: readonly FileEntry[];
}

export interface Crumb {
    readonly label: string;
    readonly path: string;
}

function parseEntry(value: unknown): FileEntry {
    const v = value as Partial<Record<keyof FileEntry, unknown>> | null;
    if (!v || typeof v.name !== 'string' || typeof v.path !== 'string' || typeof v.directory !== 'boolean') {
        throw new TypeError('Malformed file entry: ' + JSON.stringify(value));
    }
    return {name: v.name, path: v.path, directory: v.directory};
}

export function parseListing(value: unknown): FolderListing {
    const v = value as Partial<Record<keyof FolderListing, unknown>> | null;
    if (!v || typeof v.root !== 'string' || typeof v.dir !== 'string' || !Array.isArray(v.entries)
        || typeof v.truncated !== 'boolean') {
        throw new TypeError('Malformed folder listing: ' + JSON.stringify(value));
    }
    return {root: v.root, dir: v.dir, entries: v.entries.map(parseEntry), truncated: v.truncated};
}

export function parseSearch(value: unknown): FileSearch {
    const v = value as Partial<Record<keyof FileSearch, unknown>> | null;
    if (!v || typeof v.query !== 'string' || !Array.isArray(v.results)) {
        throw new TypeError('Malformed file search: ' + JSON.stringify(value));
    }
    return {query: v.query, results: v.results.map(parseEntry)};
}

/** The project's folder and each folder down to `dir`, to go back up to. */
export function breadcrumbs(root: string, dir: string): Crumb[] {
    const crumbs: Crumb[] = [{label: root, path: ''}];
    if (dir === '') return crumbs;
    const segments = dir.split('/');
    segments.forEach((segment, i) => crumbs.push({label: segment, path: segments.slice(0, i + 1).join('/')}));
    return crumbs;
}

/** The folder a path is in, `''` for the project's folder. */
export function folderOf(path: string): string {
    const slash = path.lastIndexOf('/');
    return slash < 0 ? '' : path.slice(0, slash);
}

/**
 * The project files the next prompt references, in the order they were picked. Shared by the
 * explorer, where they are picked, and the message box, which shows and sends them.
 */
export class FileReferences {
    private paths: string[] = [];
    private readonly listeners = new Set<(paths: readonly string[]) => void>();

    list(): readonly string[] {
        return this.paths;
    }

    has(path: string): boolean {
        return this.paths.includes(path);
    }

    /** Adds `path` when `referenced`, removes it otherwise. */
    set(path: string, referenced: boolean): void {
        if (referenced === this.has(path)) return;
        this.paths = referenced ? [...this.paths, path] : this.paths.filter(other => other !== path);
        this.changed();
    }

    clear(): void {
        if (this.paths.length === 0) return;
        this.paths = [];
        this.changed();
    }

    /** Calls `listener` now and after every change; returns the call that stops it. */
    subscribe(listener: (paths: readonly string[]) => void): () => void {
        this.listeners.add(listener);
        listener(this.paths);
        return () => this.listeners.delete(listener);
    }

    private changed(): void {
        for (const listener of this.listeners) listener(this.paths);
    }
}
