import {appContext} from '../context';
import {HISTORY_PATH} from '../history/model';
import {SessionList} from '../history/SessionList';
import {SessionPage} from '../history/SessionPage';
import type {RouteMatch} from '../router';

/**
 * Earlier sessions. `/history` lists and searches them; `/history/<id>` shows one session's turns,
 * so a session has a link of its own and Back returns to the search as it was.
 */
export class HistoryView extends HTMLElement {
    private list: SessionList | null = null;
    private page: SessionPage | null = null;
    private readonly cleanups: Array<() => void> = [];
    /** The session shown, or '' for the list; null before the first render. */
    private sessionId: string | null = null;

    connectedCallback(): void {
        const {router, store, history: api} = appContext();
        if (!this.list || !this.page) {
            const href = (appPath: string) => router.href(appPath);
            this.list = new SessionList(api, href);
            this.page = new SessionPage({api, href, openChat: () => router.navigate('/chat')});
            this.append(this.list.element, this.page.element);
        }
        const page = this.page;
        this.cleanups.push(store.subscribe(({state}) => page.updateState(state)));
        // Turns end while the view is away; the list is read again each time it is opened.
        void this.list.load();
        this.cleanups.push(router.subscribe(match => this.showPath(match)));
        this.sessionId = null;
        this.showPath(router.current().match);
    }

    disconnectedCallback(): void {
        for (const cleanup of this.cleanups.splice(0)) cleanup();
    }

    private showPath(match: RouteMatch | null): void {
        if (match?.route.path !== HISTORY_PATH || !this.list || !this.page) return;
        const id = match.rest.join('/');
        if (id === this.sessionId) return;
        const previous = this.sessionId;
        this.sessionId = id;
        this.list.element.hidden = id !== '';
        this.page.element.hidden = id === '';
        if (id) void this.page.show(id);
        // Within this view the shell does not move focus, so do it here; not on the first render.
        if (previous === null) return;
        if (id) this.page.heading.focus();
        else (this.list.linkTo(previous) ?? this.list.heading).focus();
    }
}
