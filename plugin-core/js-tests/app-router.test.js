import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {matchRoute, Router, toAppPath} from '../chat-ui/src/app/router.ts';
import {ROUTES} from '../chat-ui/src/app/context.ts';
import views from '../lighthouse/views.json';

const routes = [
    {path: '/chat', title: 'Chat', view: 'x-chat'},
    {path: '/changes', title: 'Changes', view: 'x-changes'},
];

describe('toAppPath', () => {
    it('strips the base', () => {
        expect(toAppPath('/app/chat', '/app')).toBe('/chat');
    });

    it('treats the bare base and a trailing slash as the root', () => {
        expect(toAppPath('/app', '/app')).toBe('/');
        expect(toAppPath('/app/', '/app')).toBe('/');
    });

    it('ignores a trailing slash on a route', () => {
        expect(toAppPath('/app/chat/', '/app')).toBe('/chat');
        expect(toAppPath('/app/chat///', '/app')).toBe('/chat');
        expect(toAppPath('/app///', '/app')).toBe('/');
        // A long run of slashes is linear work, not backtracking.
        expect(toAppPath('/app/chat' + '/'.repeat(100_000) + 'x/', '/app')).toBe('/chat' + '/'.repeat(100_000) + 'x');
    });

    it('rejects paths outside the app, including ones that only share the prefix', () => {
        expect(toAppPath('/pair', '/app')).toBeNull();
        expect(toAppPath('/apple', '/app')).toBeNull();
    });
});

describe('matchRoute', () => {
    it('matches an exact path', () => {
        expect(matchRoute('/chat', routes)).toEqual({route: routes[0], rest: []});
    });

    it('passes the remaining segments, decoded, to the route', () => {
        const match = matchRoute('/changes/src/My%20File.kt', routes);
        expect(match.route).toBe(routes[1]);
        expect(match.rest).toEqual(['src', 'My File.kt']);
    });

    it('keeps a malformed escape as typed instead of throwing', () => {
        expect(matchRoute('/changes/%E0%A4%A', routes).rest).toEqual(['%E0%A4%A']);
    });

    it('does not match a route that only shares a prefix', () => {
        expect(matchRoute('/chatter', routes)).toBeNull();
    });

    it('returns null for an unknown path', () => {
        expect(matchRoute('/nowhere', routes)).toBeNull();
    });
});

describe('Router', () => {
    let router;

    beforeEach(() => {
        history.replaceState(null, '', '/app');
        router = new Router('/app', routes, '/chat');
    });

    afterEach(() => {
        router.stop();
        document.body.innerHTML = '';
    });

    it('redirects the bare base to the default route without adding a history entry', () => {
        const before = history.length;
        router.start();
        expect(location.pathname).toBe('/app/chat');
        expect(history.length).toBe(before);
    });

    it('notifies subscribers on navigate', () => {
        router.start();
        const listener = vi.fn();
        router.subscribe(listener);
        router.navigate('/changes');
        expect(location.pathname).toBe('/app/changes');
        expect(listener).toHaveBeenCalledWith({route: routes[1], rest: []}, '/changes');
    });

    it('reports null for an unknown path so the shell can show "not found"', () => {
        router.start();
        router.navigate('/nowhere');
        expect(router.current().match).toBeNull();
    });

    it('handles clicks on in-app links without a page load', () => {
        router.start();
        document.body.innerHTML = '<a id="link" href="/app/changes"><span id="inner">Changes</span></a>';
        const event = new MouseEvent('click', {bubbles: true, cancelable: true, button: 0});
        document.getElementById('inner').dispatchEvent(event);
        expect(event.defaultPrevented).toBe(true);
        expect(location.pathname).toBe('/app/changes');
    });

    it('leaves links outside the app to the browser', () => {
        router.start();
        document.body.innerHTML = '<a id="link" href="/">Classic</a>';
        const event = new MouseEvent('click', {bubbles: true, cancelable: true, button: 0});
        document.getElementById('link').dispatchEvent(event);
        expect(event.defaultPrevented).toBe(false);
    });

    it('leaves modified clicks to the browser so "open in new tab" works', () => {
        router.start();
        document.body.innerHTML = '<a id="link" href="/app/changes">Changes</a>';
        const listener = vi.fn();
        router.subscribe(listener);
        const event = new MouseEvent('click', {bubbles: true, cancelable: true, button: 0, ctrlKey: true});
        document.getElementById('link').dispatchEvent(event);
        expect(event.defaultPrevented).toBe(false);
        expect(listener).not.toHaveBeenCalled();
    });
});

describe('Lighthouse coverage', () => {
    it('lists every navigation destination in lighthouse/views.json', () => {
        const measured = views.map(view => view.path);
        for (const route of ROUTES) {
            expect(measured, `add "/app${route.path}" to plugin-core/lighthouse/views.json`)
                .toContain('/app' + route.path);
        }
    });
});
