import {HttpError} from '../http';
import {type FileSearch, type FolderListing, parseListing, parseSearch} from './model';

export const FILES_URL = '/api/v1/files';
export const FILE_SEARCH_URL = '/api/v1/files/search';

export interface FilesDeps {
    fetch: (url: string) => Promise<Response>;
    onUnauthorized: () => void;
}

/** Browses and searches the project's files. */
export class FilesApi {
    constructor(private readonly deps: FilesDeps = {
        fetch: url => fetch(url),
        onUnauthorized: () => location.assign('/pair'),
    }) {
    }

    /** The folder at `dir`; null when it is no longer a folder of the project. */
    async list(dir: string): Promise<FolderListing | null> {
        const body = await this.get(FILES_URL + (dir ? '?dir=' + encodeURIComponent(dir) : ''));
        return body === null ? null : parseListing(body);
    }

    /** Files whose name matches `query`; rejects with the IDE's reason while it is indexing. */
    async search(query: string): Promise<FileSearch> {
        const body = await this.get(FILE_SEARCH_URL + '?q=' + encodeURIComponent(query));
        if (body === null) throw new Error('File search is not available');
        return parseSearch(body);
    }

    private async get(url: string): Promise<unknown> {
        const response = await this.deps.fetch(url);
        if (response.status === 401) {
            this.deps.onUnauthorized();
            throw new Error('This device is no longer paired');
        }
        if (response.status === 404) return null;
        if (!response.ok) throw await HttpError.of(url, response);
        return await response.json();
    }
}
