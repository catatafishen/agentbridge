import {el} from '../dom';
import {HttpError} from '../http';
import {icon} from '../icons';
import {formatSize, refusal, type Uploaded} from './attachments';

export interface Uploader {
    upload(file: File): Promise<Uploaded>;
}

type State =
    | { readonly kind: 'uploading' }
    | { readonly kind: 'ready'; readonly uploaded: Uploaded }
    | { readonly kind: 'failed'; readonly reason: string };

interface Item {
    readonly file: File;
    state: State;
    readonly chip: HTMLLIElement;
}

/**
 * The Attach button and the files picked with it, each shown as a chip that says whether it is
 * still uploading, ready, or why it failed, with a button to remove it. Files upload as soon as
 * they are picked, so sending does not wait for them.
 */
export class AttachmentTray {
    readonly button = el('button', {
        type: 'button', class: 'button button-quiet attach-button', title: 'Attach files',
    }, icon('attach'), el('span', {class: 'visually-hidden'}, 'Attach files'));
    readonly element = el('ul', {class: 'attachment-list', 'aria-label': 'Attachments'});
    private readonly input = el('input', {type: 'file', multiple: '', 'aria-label': 'Files to attach'});
    private items: Item[] = [];

    constructor(private readonly uploader: Uploader) {
        this.input.hidden = true;
        this.element.hidden = true;
        this.button.addEventListener('click', () => this.input.click());
        this.input.addEventListener('change', () => {
            this.add(Array.from(this.input.files ?? []));
            // Picking the same file again must fire change again.
            this.input.value = '';
        });
    }

    /** The hidden file input, which must be in the document for some browsers to open it. */
    get picker(): HTMLInputElement {
        return this.input;
    }

    add(files: readonly File[]): void {
        for (const file of files) {
            const item: Item = {file, state: {kind: 'uploading'}, chip: el('li', {class: 'attachment'})};
            this.items.push(item);
            const refused = refusal(file);
            if (refused) {
                item.state = {kind: 'failed', reason: refused};
            } else {
                this.uploader.upload(file)
                    .then(uploaded => this.settle(item, {kind: 'ready', uploaded}))
                    .catch((cause: unknown) => {
                        console.warn('[AgentBridge] attachment upload failed', cause);
                        const reason = cause instanceof HttpError && cause.reason ? cause.reason : 'Upload failed';
                        this.settle(item, {kind: 'failed', reason});
                    });
            }
            this.render(item);
        }
        this.showList();
    }

    /**
     * The upload ids to send, in the order the files were picked; null while one is uploading or
     * has failed, as sending then would leave it out.
     */
    ids(): string[] | null {
        const ids: string[] = [];
        for (const item of this.items) {
            if (item.state.kind !== 'ready') return null;
            ids.push(item.state.uploaded.id);
        }
        return ids;
    }

    /** What stands in the way of sending, for the message box to say; null when nothing does. */
    problem(): string | null {
        if (this.items.some(item => item.state.kind === 'uploading')) return 'Wait for the attachments to upload.';
        if (this.items.some(item => item.state.kind === 'failed')) return 'Remove the attachments that failed.';
        return null;
    }

    /** Forgets every attachment, as after sending them. */
    clear(): void {
        this.items = [];
        this.element.replaceChildren();
        this.showList();
    }

    /** Shows or hides the button and the chips; they stay picked while hidden. */
    setAvailable(available: boolean): void {
        this.button.hidden = !available;
        this.element.dataset.unavailable = String(!available);
        this.showList();
    }

    private settle(item: Item, state: State): void {
        // Removed while it uploaded: nothing to show.
        if (!this.items.includes(item)) return;
        item.state = state;
        this.render(item);
    }

    private remove(item: Item): void {
        this.items = this.items.filter(other => other !== item);
        item.chip.remove();
        this.showList();
        this.button.focus();
    }

    private render(item: Item): void {
        const name = item.state.kind === 'ready' ? item.state.uploaded.name : item.file.name;
        const remove = el('button', {
            type: 'button', class: 'attachment-remove', 'aria-label': `Remove ${name}`,
        }, '×');
        remove.addEventListener('click', () => this.remove(item));
        item.chip.dataset.state = item.state.kind;
        item.chip.replaceChildren(
            el('span', {class: 'attachment-name'}, name),
            el('span', {class: 'attachment-status'}, status(item)),
            remove);
        // Appended once, so a chip keeps its place when its upload finishes.
        if (item.chip.parentNode !== this.element) this.element.append(item.chip);
    }

    private showList(): void {
        this.element.hidden = this.items.length === 0 || this.element.dataset.unavailable === 'true';
    }
}

function status(item: Item): string {
    switch (item.state.kind) {
        case 'uploading':
            return 'Uploading…';
        case 'failed':
            return item.state.reason;
        case 'ready':
            return item.state.uploaded.image ? `Image, ${formatSize(item.file.size)}` : formatSize(item.file.size);
    }
}
