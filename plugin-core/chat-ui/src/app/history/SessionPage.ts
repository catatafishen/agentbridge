import {renderEntry} from '../chat/renderEntry';
import {el} from '../dom';
import {lineCounts} from '../review/ChangesList';
import type {HistoryApi} from './HistoryApi';
import {type CommitRef, formatDateTime, HISTORY_PATH, type SessionDetail, shortHash, type Turn,} from './model';

function commitList(commits: readonly CommitRef[]): HTMLElement {
    return el('ul', {class: 'commit-list'}, ...commits.map(commit => el('li', {},
        el('code', {class: 'commit-hash'}, shortHash(commit.hash)),
        commit.message && el('span', {}, ' ' + commit.message))));
}

/** One session: its turns, oldest first, each opening to what was said and done in it. */
export class SessionPage {
    readonly heading = el('h1', {class: 'session-heading', tabindex: '-1'}, 'Session');
    private readonly meta = el('p', {class: 'change-meta'});
    private readonly status = el('p', {class: 'view-lead'});
    private readonly error = el('p', {class: 'form-error', role: 'alert'});
    private readonly turns = el('ol', {class: 'turn-list'});
    readonly element: HTMLElement;
    private shownId: string | null = null;
    private requestId = 0;

    constructor(private readonly api: Pick<HistoryApi, 'session' | 'turn'>, href: (appPath: string) => string) {
        this.element = el('section', {class: 'view history-session'},
            el('a', {class: 'back-link', href: href(HISTORY_PATH)}, '← All sessions'),
            this.heading, this.meta, this.status, this.error, this.turns);
    }

    /** Shows the session with this id, reading it again when it is not the one on screen. */
    async show(id: string): Promise<void> {
        if (id === this.shownId) return;
        this.shownId = id;
        const request = ++this.requestId;
        this.heading.textContent = 'Session';
        this.meta.replaceChildren();
        this.turns.replaceChildren();
        this.error.textContent = '';
        this.status.textContent = 'Loading the session…';
        try {
            const session = await this.api.session(id);
            if (request !== this.requestId) return;
            if (session) this.showSession(session);
            else this.status.textContent = 'There is no such session. It may have been deleted in the IDE.';
        } catch (cause) {
            if (request !== this.requestId) return;
            console.error('[AgentBridge] could not load a session', cause);
            // Shown again on the next visit, so the user can retry by going back and forth.
            this.shownId = null;
            this.status.textContent = '';
            this.error.textContent = 'Could not load this session. Check the connection and try again.';
        }
    }

    private showSession(session: SessionDetail): void {
        this.heading.textContent = session.label;
        this.meta.replaceChildren(
            el('span', {}, `${session.agent} · ${formatDateTime(session.started)}`),
            session.current ? el('span', {class: 'badge', 'data-status': 'current'}, 'Current') : '');
        this.status.textContent = session.turns.length === 1 ? '1 turn' : `${session.turns.length} turns`;
        this.turns.replaceChildren(...session.turns.map(turn => this.turnItem(turn)));
    }

    private turnItem(turn: Turn): HTMLElement {
        const facts = [formatDateTime(turn.started)];
        if (turn.branch) facts.push(turn.branch);
        if (turn.commits.length > 0) facts.push(turn.commits.length === 1 ? '1 commit' : `${turn.commits.length} commits`);
        const body = el('div', {class: 'chip-body turn-body'});
        const details = el('details', {class: 'chip turn'},
            el('summary', {class: 'chip-summary turn-summary'},
                el('span', {class: 'turn-prompt'}, turn.prompt || '(no prompt)'),
                el('span', {class: 'chip-description'}, facts.join(' · ')),
                (turn.linesAdded > 0 || turn.linesRemoved > 0) && lineCounts(turn)),
            body);
        let loaded = false;
        details.addEventListener('toggle', () => {
            if (!details.open || loaded) return;
            loaded = true;
            void this.showTurn(turn, body).catch(() => {
                loaded = false;
            });
        });
        return el('li', {}, details);
    }

    /** Fills a turn's body with its transcript; rejects, after saying so, when it cannot be read. */
    private async showTurn(turn: Turn, body: HTMLElement): Promise<void> {
        body.replaceChildren(el('p', {class: 'detail-note'}, 'Loading…'));
        try {
            const transcript = await this.api.turn(turn.id);
            if (!transcript) {
                body.replaceChildren(el('p', {class: 'detail-note'}, 'This turn has nothing recorded.'));
                return;
            }
            const entries = transcript.entries.map(renderEntry).filter(element => element !== null);
            body.replaceChildren(
                turn.commits.length > 0 ? commitList(turn.commits) : '',
                el('div', {class: 'history-transcript'}, ...entries),
                transcript.truncated
                    ? el('p', {class: 'detail-note'}, 'This turn is longer than shown. The rest is in the IDE.')
                    : '');
        } catch (cause) {
            console.error('[AgentBridge] could not load a turn', cause);
            body.replaceChildren(el('p', {class: 'form-error'},
                'Could not load this turn. Close it and open it again to retry.'));
            throw cause;
        }
    }
}
