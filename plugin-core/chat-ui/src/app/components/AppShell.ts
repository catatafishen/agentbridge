import {appContext, ROUTES} from '../context';
import {el} from '../dom';
import {icon} from '../icons';
import type {RouteMatch} from '../router';
import type {LinkStatus, StoreSnapshot} from '../store';

const NOT_FOUND_VIEW = 'ab-not-found-view';

/** What the status pill says, from the link to the IDE and the agent's state. */
export function describeStatus(snapshot: StoreSnapshot): { label: string; tone: 'ok' | 'busy' | 'idle' | 'error' } {
    const link: LinkStatus = snapshot.link;
    if (link === 'offline') return {label: 'Reconnecting…', tone: 'error'};
    if (link === 'connecting' || !snapshot.state) return {label: 'Connecting…', tone: 'idle'};
    if (!snapshot.state.connected) return {label: 'No agent connected', tone: 'idle'};
    if (snapshot.state.running) return {label: 'Agent working', tone: 'busy'};
    return {label: 'Agent ready', tone: 'ok'};
}

/**
 * The frame around every view: header with project and status, the five-destination navigation
 * (a bottom bar on phones, a side rail on wider screens — the layout is all CSS), and the outlet.
 */
export class AppShell extends HTMLElement {
    private outlet!: HTMLElement;
    private projectName!: HTMLElement;
    private statusLabel!: HTMLElement;
    private statusPill!: HTMLElement;
    private readonly navLinks = new Map<string, HTMLAnchorElement>();
    private readonly cleanups: Array<() => void> = [];
    private currentView = '';
    private firstRender = true;

    connectedCallback(): void {
        if (this.outlet) return;
        const {router, store} = appContext();

        const skip = el('a', {class: 'skip-link', href: '#main'}, 'Skip to content');
        // A fragment link must not be handled as a route change.
        skip.addEventListener('click', event => {
            event.preventDefault();
            this.outlet.focus();
        });

        this.projectName = el('span', {class: 'app-project'}, 'AgentBridge');
        this.statusLabel = el('span', {class: 'status-label'});
        this.statusPill = el('p', {class: 'status-pill', role: 'status'},
            el('span', {class: 'status-dot', 'aria-hidden': 'true'}), this.statusLabel);
        const header = el('header', {class: 'app-header'}, this.projectName, this.statusPill);

        const list = el('ul', {class: 'app-nav-list'});
        for (const route of ROUTES) {
            const link = el('a', {class: 'app-nav-link', href: router.href(route.path)},
                icon(route.icon), el('span', {class: 'app-nav-label'}, route.title));
            this.navLinks.set(route.path, link);
            list.append(el('li', {}, link));
        }
        const nav = el('nav', {class: 'app-nav', 'aria-label': 'Main'}, list);

        this.outlet = el('main', {class: 'app-main', id: 'main', tabindex: '-1'});
        this.append(skip, header, nav, this.outlet);

        this.cleanups.push(
            router.subscribe(match => this.showRoute(match)),
            store.subscribe(snapshot => this.showStatus(snapshot)),
        );
        this.showRoute(router.current().match);
    }

    disconnectedCallback(): void {
        for (const cleanup of this.cleanups.splice(0)) cleanup();
    }

    private showRoute(match: RouteMatch | null): void {
        const view = match ? match.route.view : NOT_FOUND_VIEW;
        for (const [path, link] of this.navLinks) {
            if (match?.route.path === path) link.setAttribute('aria-current', 'page');
            else link.removeAttribute('aria-current');
        }
        document.title = (match ? match.route.title : 'Not found') + ' · AgentBridge';
        if (view === this.currentView) return;
        this.currentView = view;
        this.outlet.replaceChildren(document.createElement(view));
        // Move focus to the new view so keyboard and screen-reader users land in it; not on the
        // initial load, where that would skip the header.
        if (!this.firstRender) this.outlet.focus();
        this.firstRender = false;
    }

    private showStatus(snapshot: StoreSnapshot): void {
        if (snapshot.state) this.projectName.textContent = snapshot.state.project;
        const status = describeStatus(snapshot);
        this.statusLabel.textContent = status.label;
        this.statusPill.dataset.tone = status.tone;
    }
}
