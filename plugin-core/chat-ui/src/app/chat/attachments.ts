/**
 * Files attached to the next prompt. Each is uploaded as soon as it is picked
 * (`POST /api/v1/chat/attachments`, WebPromptRoutes.java) and the prompt then names it by id.
 */
import {HttpError} from '../http';

export const ATTACHMENTS_URL = '/api/v1/chat/attachments';
/** The IDE refuses anything larger; checked here first so a large file is not sent for nothing. */
export const MAX_ATTACHMENT_MEGABYTES = 10;
export const MAX_ATTACHMENT_BYTES = MAX_ATTACHMENT_MEGABYTES * 1024 * 1024;

export interface Uploaded {
    readonly id: string;
    /** The name the IDE saved it under, which may differ from the picked file's. */
    readonly name: string;
    /** Whether the agent gets it as an image rather than as a file. */
    readonly image: boolean;
}

export function parseUploaded(body: unknown): Uploaded {
    const value = body as Record<string, unknown> | null;
    if (typeof value?.id !== 'string' || typeof value.name !== 'string' || typeof value.image !== 'boolean') {
        throw new TypeError('Malformed attachment');
    }
    return {id: value.id, name: value.name, image: value.image};
}

/** A size for people: "820 B", "14 kB", "3.2 MB". */
export function formatSize(bytes: number): string {
    if (bytes < 1000) return `${bytes} B`;
    if (bytes < 1_000_000) return `${Math.round(bytes / 1000)} kB`;
    return `${(bytes / 1_000_000).toFixed(1)} MB`;
}

/** Why `file` cannot be attached, or null when it can. */
export function refusal(file: Pick<File, 'size'>): string | null {
    if (file.size > MAX_ATTACHMENT_BYTES) return `Over ${MAX_ATTACHMENT_MEGABYTES} MB`;
    if (file.size === 0) return 'Empty file';
    return null;
}

export interface AttachmentDeps {
    fetch: (url: string, init: RequestInit) => Promise<Response>;
    onUnauthorized: () => void;
}

export class AttachmentApi {
    constructor(private readonly deps: AttachmentDeps = {
        fetch: (url, init) => fetch(url, init),
        onUnauthorized: () => location.assign('/pair'),
    }) {
    }

    /** Uploads `file`; rejects with an {@link HttpError} the server explained when it refuses it. */
    async upload(file: File): Promise<Uploaded> {
        const url = `${ATTACHMENTS_URL}?name=${encodeURIComponent(file.name)}`;
        const response = await this.deps.fetch(url, {
            method: 'POST',
            headers: {'Content-Type': 'application/octet-stream'},
            body: file,
        });
        if (response.status === 401) {
            this.deps.onUnauthorized();
            throw new Error('This device is no longer paired');
        }
        if (!response.ok) throw await HttpError.of(url, response);
        return parseUploaded(await response.json());
    }
}
