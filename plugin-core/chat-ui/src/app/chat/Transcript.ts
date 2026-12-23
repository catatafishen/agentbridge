import {el} from '../dom';
import type {ChatEntry, ChatState} from './model';
import {renderEntry} from './renderEntry';

/** How close to the end the reader must be for new content to keep the view at the end. */
const PINNED_DISTANCE_PX = 80;

interface Rendered {
    readonly entry: ChatEntry;
    readonly node: HTMLElement | null;
}

/**
 * The scrolling list of entries. Only entries that changed are drawn again, so a chip the reader
 * opened stays open and the page does not jump while text streams in.
 */
export class Transcript {
    readonly element: HTMLElement;
    private readonly list = el('div', {class: 'chat-list'});
    private readonly lead = el('p', {class: 'chat-note'});
    private readonly working = el('p', {class: 'chat-note chat-working'}, 'The agent is working…');
    private readonly rendered = new Map<string, Rendered>();
    private everLoaded = false;

    constructor() {
        this.lead.hidden = true;
        this.working.hidden = true;
        // A scrolling area must be reachable by keyboard, which needs a role and a name.
        this.element = el('div', {class: 'chat-scroll', role: 'region', 'aria-label': 'Conversation', tabindex: '0'},
            this.lead, this.list, this.working);
    }

    update(chat: ChatState, loaded: boolean, running: boolean): void {
        const scroller = this.element;
        const pinned = scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight < PINNED_DISTANCE_PX;

        this.reconcile(chat.entries);
        this.working.hidden = !running;
        this.lead.hidden = !loaded || !(chat.truncated || chat.entries.length === 0);
        this.lead.textContent = chat.truncated
            ? 'Earlier messages are not shown here. The whole conversation is in the IDE.'
            : 'No messages yet.';

        if (pinned || (loaded && !this.everLoaded)) scroller.scrollTop = scroller.scrollHeight;
        this.everLoaded ||= loaded;
    }

    private reconcile(entries: readonly ChatEntry[]): void {
        const ids = new Set(entries.map(entry => entry.id));
        for (const [id, item] of this.rendered) {
            if (ids.has(id)) continue;
            item.node?.remove();
            this.rendered.delete(id);
        }
        let cursor = this.list.firstChild;
        for (const entry of entries) {
            const old = this.rendered.get(entry.id)?.node ?? null;
            if (old !== null && old === cursor) {
                // Already in place; drawing it again replaces or removes it right there.
                cursor = old.nextSibling;
                this.nodeFor(entry);
                continue;
            }
            const node = this.nodeFor(entry);
            if (node) this.list.insertBefore(node, cursor);
        }
    }

    /** The element for an entry, drawn again only if the entry changed. */
    private nodeFor(entry: ChatEntry): HTMLElement | null {
        const previous = this.rendered.get(entry.id);
        if (previous?.entry === entry) return previous.node;
        const node = renderEntry(entry);
        const old = previous?.node;
        if (node instanceof HTMLDetailsElement && old instanceof HTMLDetailsElement) node.open = old.open;
        if (old && node) old.replaceWith(node);
        else old?.remove();
        this.rendered.set(entry.id, {entry, node});
        return node;
    }
}
