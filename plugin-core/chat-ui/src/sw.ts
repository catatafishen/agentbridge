/**
 * Service worker of the AgentBridge web UI.
 *
 * - Shows a page explaining what to check when the IDE cannot be reached.
 * - Shows Web Push notifications and opens the page that answers them when one is tapped.
 */

/// <reference lib="webworker" />

import {noticeFor, pushKind} from './app/push/notification';

declare const self: ServiceWorkerGlobalScope;

self.addEventListener('install', () => void self.skipWaiting());
self.addEventListener('activate', e => e.waitUntil(self.clients.claim()));

// ── Offline page ────────────────────────────────────────────────────────────

const OFFLINE_HTML = `<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>AgentBridge: IDE not reachable</title></head>
<body style="font-family:system-ui,sans-serif;padding:2em;max-width:36em;margin:auto;line-height:1.5">
<h1 style="font-size:1.4em">The IDE cannot be reached</h1>
<p>Check that:</p>
<ul>
<li>the IDE is running and its web server is on (Settings, AgentBridge, Web Access),</li>
<li>this device is on the same network as the computer,</li>
<li>the AgentBridge certificate is installed on this device, if the server uses HTTPS.</li>
</ul>
<p><a href="/app">Try again</a></p>
</body></html>`;

self.addEventListener('fetch', e => {
    // Only page loads get the offline page; API calls and the event stream fail as they are,
    // so the app can show its own state.
    if (e.request.mode !== 'navigate') return;
    e.respondWith(fetch(e.request).catch(() => new Response(OFFLINE_HTML, {
        status: 503,
        headers: {'Content-Type': 'text/html; charset=utf-8'},
    })));
});

// ── Web Push ────────────────────────────────────────────────────────────────

/** The project's name, from this server; empty when it cannot be read (not paired, offline). */
async function projectName(): Promise<string> {
    try {
        const response = await fetch('/api/v1/state', {credentials: 'same-origin'});
        if (!response.ok) return '';
        const state = await response.json() as { project?: unknown };
        return typeof state.project === 'string' ? state.project : '';
    } catch {
        return '';
    }
}

/** Whether the user is looking at the app right now, in which case the page shows it already. */
async function appInFocus(): Promise<boolean> {
    const windows = await self.clients.matchAll({type: 'window', includeUncontrolled: true});
    return windows.some(w => w.focused && w.visibilityState === 'visible');
}

self.addEventListener('push', e => {
    e.waitUntil((async () => {
        if (await appInFocus()) return;
        let payload: unknown = null;
        try {
            payload = e.data?.json();
        } catch {
            // Not JSON: shown as the generic notice below.
        }
        const notice = noticeFor(pushKind(payload), await projectName());
        try {
            await self.registration.showNotification(notice.title, {
                body: notice.body,
                icon: '/icon-192.png',
                badge: '/badge-96.png',
                tag: notice.tag,
                data: {url: notice.url},
                // Alerts again when it replaces a notification with the same tag.
                renotify: true,
            } as NotificationOptions);
        } catch {
            // Permission was revoked after subscribing; nothing to show it with.
        }
    })());
});

self.addEventListener('notificationclick', e => {
    e.notification.close();
    const url = (e.notification.data as { url?: string } | undefined)?.url ?? '/app';
    e.waitUntil((async () => {
        const windows = await self.clients.matchAll({type: 'window', includeUncontrolled: true});
        const open = windows.find(w => new URL(w.url).origin === self.location.origin);
        if (open) {
            await open.focus();
            await open.navigate(url);
            return;
        }
        await self.clients.openWindow(url);
    })());
});
