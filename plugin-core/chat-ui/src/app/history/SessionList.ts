import {el} from '../dom';
import {lineCounts} from '../review/ChangesList';
import type {HistoryApi} from './HistoryApi';
import {formatDateTime, sessionFacts, sessionPath, type SessionQuery, type SessionSummary} from './model';

/** How long typing pauses before the search runs. */
export const SEARCH_DELAY_MS = 300;

/** "12 sessions", or what to do when none match. */
export function resultSummary(count: number, hasMore: boolean, query: SessionQuery): string {
    if (count === 0) {
        return query.text.trim() || query.branch
            ? 'No sessions match. Try other words, or every branch.'
            : 'No sessions yet. Conversations with the agent show up here once they have a turn.';
    }
    const sessions = count === 1 ? '1 session' : `${count} sessions`;
    return hasMore ? `${sessions} shown, most recent first` : sessions;
}

/**
 * Earlier sessions, most recently active first, searchable by text (names, prompts, branches and
 * commits) and filtered by branch. Each links to its own page.
 */
export class SessionList {
    readonly heading = el('h1', {tabindex: '-1'}, 'History');
    private readonly text = el('input', {
        type: 'search', id: 'history-search', class: 'text-input', autocomplete: 'off',
        placeholder: 'Prompt, branch or commit',
    });
    private readonly branch = el('select', {id: 'history-branch', class: 'text-input'},
        el('option', {value: ''}, 'All branches'));
    private readonly status = el('p', {class: 'view-lead', 'aria-live': 'polite'}, 'Loading sessions…');
    private readonly error = el('p', {class: 'form-error', role: 'alert'});
    private readonly list = el('ul', {class: 'session-list'});
    private readonly more = el('button', {type: 'button', class: 'button button-quiet', hidden: ''}, 'Show more');
    readonly element = el('section', {class: 'view history'},
        this.heading,
        el('form', {class: 'history-search', role: 'search'},
            el('div', {class: 'field'},
                el('label', {for: 'history-search'}, 'Search sessions'), this.text),
            el('div', {class: 'field'},
                el('label', {for: 'history-branch'}, 'Branch'), this.branch)),
        this.status, this.error, this.list, this.more);
    private sessions: SessionSummary[] = [];
    private requestId = 0;
    private timer: ReturnType<typeof setTimeout> | null = null;

    constructor(private readonly api: Pick<HistoryApi, 'search'>,
                private readonly href: (appPath: string) => string) {
        const form = this.element.querySelector('form');
        form?.addEventListener('submit', event => {
            event.preventDefault();
            void this.load();
        });
        this.text.addEventListener('input', () => {
            if (this.timer !== null) clearTimeout(this.timer);
            this.timer = setTimeout(() => void this.load(), SEARCH_DELAY_MS);
        });
        this.branch.addEventListener('change', () => void this.load());
        this.more.addEventListener('click', () => void this.load(this.sessions.length));
    }

    query(): SessionQuery {
        return {text: this.text.value, branch: this.branch.value};
    }

    /** Searches again from the first page, or loads the page after `offset` sessions. */
    async load(offset = 0): Promise<void> {
        if (this.timer !== null) clearTimeout(this.timer);
        this.timer = null;
        const id = ++this.requestId;
        const query = this.query();
        this.error.textContent = '';
        this.more.disabled = true;
        if (offset === 0) this.status.textContent = 'Loading sessions…';
        try {
            const page = await this.api.search(query, offset);
            // A newer search was started meanwhile; its result is the one to show.
            if (id !== this.requestId) return;
            this.sessions = offset === 0 ? [...page.sessions] : [...this.sessions, ...page.sessions];
            this.showBranches(page.branches);
            this.status.textContent = resultSummary(this.sessions.length, page.hasMore, query);
            this.list.replaceChildren(...this.sessions.map(session => this.item(session)));
            this.more.hidden = !page.hasMore;
        } catch (cause) {
            if (id !== this.requestId) return;
            console.error('[AgentBridge] could not load the session history', cause);
            this.status.textContent = '';
            this.error.textContent = 'Could not load the history. Check the connection and try again.';
        } finally {
            if (id === this.requestId) this.more.disabled = false;
        }
    }

    /** The link to a session's page, to move focus back to when returning from it. */
    linkTo(sessionId: string): HTMLAnchorElement | null {
        return [...this.list.querySelectorAll<HTMLAnchorElement>('a[data-session]')]
            .find(link => link.dataset.session === sessionId) ?? null;
    }

    private showBranches(branches: readonly string[]): void {
        const selected = this.branch.value;
        const names = selected && !branches.includes(selected) ? [selected, ...branches] : branches;
        this.branch.replaceChildren(el('option', {value: ''}, 'All branches'),
            ...names.map(name => el('option', {value: name}, name)));
        this.branch.value = selected;
    }

    private item(session: SessionSummary): HTMLElement {
        const meta = [formatDateTime(session.lastActivity), session.agent, sessionFacts(session)];
        return el('li', {}, el('a', {
                class: 'session-link', href: this.href(sessionPath(session.id)), 'data-session': session.id,
            },
            el('span', {class: 'session-title'},
                el('span', {class: 'session-label'}, session.label),
                session.current && el('span', {class: 'badge', 'data-status': 'current'}, 'Current')),
            session.matchedPrompt && session.matchedPrompt !== session.label
            && el('span', {class: 'session-match'}, session.matchedPrompt),
            el('span', {class: 'session-meta'},
                el('span', {}, meta.join(' · ')),
                session.branches.length > 0 && el('span', {class: 'session-branches'}, session.branches.join(', ')),
                (session.linesAdded > 0 || session.linesRemoved > 0) && lineCounts(session))));
    }
}
