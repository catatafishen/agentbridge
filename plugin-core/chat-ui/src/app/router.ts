/**
 * Client-side routing for the app shell. Every view has its own URL, so the browser's back
 * button, deep links and notification taps all work.
 */

export interface RouteDefinition {
    /** Path below the base, e.g. `/chat`. */
    readonly path: string;
    /** Shown in the navigation and the document title. */
    readonly title: string;
    /** Custom element tag that renders the view. */
    readonly view: string;
}

export interface RouteMatch {
    readonly route: RouteDefinition;
    /** Path segments after the route's own path, e.g. a file path under `/changes`. */
    readonly rest: readonly string[];
}

export type RouteListener = (match: RouteMatch | null, path: string) => void;

/** Removes the base and any trailing slash, so `/app/chat/` and `/app/chat` are the same route. */
export function toAppPath(pathname: string, base: string): string | null {
    if (pathname !== base && !pathname.startsWith(base + '/')) return null;
    // A loop rather than /\/+$/, which backtracks on a long run of slashes.
    let end = pathname.length;
    while (end > base.length && pathname.charAt(end - 1) === '/') end--;
    const rest = pathname.slice(base.length, end);
    return rest === '' ? '/' : rest;
}

/** Finds the route whose path is `appPath` or a parent of it. */
export function matchRoute(appPath: string, routes: readonly RouteDefinition[]): RouteMatch | null {
    for (const route of routes) {
        if (appPath === route.path) return {route, rest: []};
        if (appPath.startsWith(route.path + '/')) {
            const rest = appPath.slice(route.path.length + 1).split('/').map(decodeSegment);
            return {route, rest};
        }
    }
    return null;
}

function decodeSegment(segment: string): string {
    try {
        return decodeURIComponent(segment);
    } catch {
        // A malformed escape is shown as typed rather than failing the whole navigation.
        return segment;
    }
}

export class Router {
    private readonly listeners = new Set<RouteListener>();
    private started = false;

    constructor(
        private readonly base: string,
        private readonly routes: readonly RouteDefinition[],
        private readonly defaultPath: string,
    ) {
    }

    start(): void {
        if (this.started) return;
        this.started = true;
        window.addEventListener('popstate', this.notify);
        document.addEventListener('click', this.onClick);
        if (toAppPath(location.pathname, this.base) === '/') {
            history.replaceState(null, '', this.href(this.defaultPath));
        }
        this.notify();
    }

    stop(): void {
        this.started = false;
        window.removeEventListener('popstate', this.notify);
        document.removeEventListener('click', this.onClick);
    }

    subscribe(listener: RouteListener): () => void {
        this.listeners.add(listener);
        return () => this.listeners.delete(listener);
    }

    /** The URL for an app path, for use in `href` attributes. */
    href(appPath: string): string {
        return this.base + appPath;
    }

    navigate(appPath: string): void {
        if (toAppPath(location.pathname, this.base) !== appPath) {
            history.pushState(null, '', this.href(appPath));
        }
        this.notify();
    }

    current(): { match: RouteMatch | null; path: string } {
        const path = toAppPath(location.pathname, this.base) ?? '/';
        return {match: matchRoute(path, this.routes), path};
    }

    private readonly notify = (): void => {
        const {match, path} = this.current();
        for (const listener of this.listeners) listener(match, path);
    };

    /**
     * Turns clicks on in-app links into client-side navigations. Modified clicks (new tab,
     * download) and links that leave the app keep the browser's behaviour.
     */
    private readonly onClick = (event: MouseEvent): void => {
        if (event.defaultPrevented || event.button !== 0) return;
        if (event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
        const anchor = (event.target as Element | null)?.closest?.('a[href]') as HTMLAnchorElement | null;
        if (!anchor || anchor.target || anchor.hasAttribute('download')) return;
        const url = new URL(anchor.href, location.href);
        if (url.origin !== location.origin) return;
        const appPath = toAppPath(url.pathname, this.base);
        if (appPath === null) return;
        event.preventDefault();
        this.navigate(appPath);
    };
}
