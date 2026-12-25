/**
 * Serves the built web UI (plugin-core/chat-ui/dist) with canned API responses, standing in for
 * the IDE's web server. Used by the Lighthouse run and for looking at a view by hand:
 *
 *   npm run serve            # http://localhost:9750, fixture "default"
 *   FIXTURE=running npm run serve
 *
 * It mirrors the routes and response headers of WebAppRoutes.java, WebReviewRoutes.java,
 * WebActivityRoutes.java, WebHistoryRoutes.java, WebSettingsRoutes.java, WebPushRoutes.java,
 * WebFileRoutes.java, ChatWebServer.java and WebAuth.java; keep them
 * in step, or Lighthouse measures something production does not serve.
 */
import {createServer} from 'node:http';
import {readFile} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';
import path from 'node:path';
import {fixtureDiff, fixtureFileSearch, fixtureFolder, FIXTURES, fixtureToolCall} from './fixtures.mjs';

const DIST = fileURLToPath(new URL('../chat-ui/dist/', import.meta.url));

const ASSETS = {
    'app.js': 'text/javascript; charset=utf-8',
    'app.css': 'text/css; charset=utf-8',
    'theme-init.js': 'text/javascript; charset=utf-8',
};
const HTML = 'text/html; charset=utf-8';
const JSON_TYPE = 'application/json; charset=utf-8';
/**
 * The action endpoints of ChatWebServer.java, WebReviewRoutes.java and WebHistoryRoutes.java that
 * the web UI posts to.
 */
const ACTIONS = new Set(['/prompt', '/nudge', '/stop', '/permission', '/cancel-nudge', '/connect', '/disconnect',
    '/queue', '/cancel-queued', '/question-action',
    '/set-model',
    '/api/v1/review/approve', '/api/v1/review/unapprove', '/api/v1/review/approve-all', '/api/v1/review/revert',
    '/api/v1/history/resume', '/api/v1/push/subscribe', '/api/v1/push/unsubscribe']);
/**
 * What WebAppearanceRoutes.java sends: here not the defaults, so the views are measured with colours
 * someone picked (the user's in coral, the agent's in purple, edits in pink).
 */
const APPEARANCE = {
    light: {
        user: '#c65050', agent: '#7b5dae', read: '#1e887e', search: '#286bc0',
        edit: '#b85878', execute: '#2a802a', other: '#686868',
    },
    dark: {
        user: '#e57373', agent: '#9c78d8', read: '#26a69a', search: '#569cd6',
        edit: '#d87093', execute: '#96c896', other: '#b0b0b0',
    },
};
/** What WebCommandRoutes.java lists while an agent runs: the plugin's commands, then the agent's. */
const SLASH_COMMANDS = [
    {name: '/session-restart', description: 'Restart the current session (keep history)'},
    {name: '/session-clear', description: 'Clear the current session and start fresh'},
    {name: '/compact', description: 'Summarise the conversation to free context'},
];
/** A well-formed P-256 public key (65 bytes, uncompressed), so a browser can subscribe with it. */
const PUSH_PUBLIC_KEY = 'BEl62iUYgUivxIkv69yViEuiBIa-Ib9-SkvMeAtA3LFgDzkrxZJjSgSnfckjBJuBkr3qBUYIHBQFLXYp5Nksh8U';
const MANIFEST = fileURLToPath(new URL('../chat-ui/src/manifest.json', import.meta.url));
const CONTENT_SECURITY_POLICY = "default-src 'self'; img-src 'self' data:; object-src 'none'; base-uri 'self'; "
    + "form-action 'self'; frame-ancestors 'none'";
const PAIR_MESSAGE_MARKER = '<!--PAIR_MESSAGE-->';
const PAIR_ERROR = '<p class="pair-error" role="alert">That code is not valid or has expired. '
    + 'Open the Web Access settings in the IDE to get a new one.</p>';
const ICON = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><rect width="24" height="24" rx="5" fill="#2a57c8"/></svg>';

function send(res, status, contentType, body) {
    const headers = {
        'Content-Type': contentType,
        'Cache-Control': 'no-cache',
        'X-Content-Type-Options': 'nosniff',
        'Referrer-Policy': 'same-origin',
    };
    if (contentType === HTML) headers['Content-Security-Policy'] = CONTENT_SECURITY_POLICY;
    res.writeHead(status, headers);
    res.end(body);
}

/** Sends `body` as JSON, or a 404 with `missing` when there is none. */
function sendFound(res, body, missing) {
    if (body) send(res, 200, JSON_TYPE, JSON.stringify(body));
    else send(res, 404, JSON_TYPE, JSON.stringify({error: missing}));
}

/**
 * @param {{fixture?: string}} options
 * @returns {{server: import('node:http').Server, setFixture: (name: string) => void}}
 */
export function createFixtureServer(options = {}) {
    let fixture = options.fixture ?? 'default';
    const setFixture = name => {
        if (!(name in FIXTURES)) throw new Error(`Unknown fixture "${name}". Known: ${Object.keys(FIXTURES).join(', ')}`);
        fixture = name;
    };
    setFixture(fixture);

    const server = createServer(async (req, res) => {
        const url = new URL(req.url, 'http://localhost');
        try {
            if (url.pathname === '/pair') {
                const template = await readFile(path.join(DIST, 'pair.html'), 'utf8');
                const message = url.searchParams.has('error') ? PAIR_ERROR : '';
                send(res, 200, HTML, template.replace(PAIR_MESSAGE_MARKER, message));
            } else if (url.pathname === '/app' || url.pathname.startsWith('/app/')) {
                send(res, 200, HTML, await readFile(path.join(DIST, 'app.html')));
            } else if (url.pathname.startsWith('/assets/') && url.pathname.slice('/assets/'.length) in ASSETS) {
                const name = url.pathname.slice('/assets/'.length);
                send(res, 200, ASSETS[name], await readFile(path.join(DIST, name)));
            } else if (url.pathname === '/icon.svg') {
                send(res, 200, 'image/svg+xml', ICON);
            } else if (url.pathname === '/sw.js') {
                send(res, 200, 'text/javascript; charset=utf-8', await readFile(path.join(DIST, 'sw.js')));
            } else if (url.pathname === '/manifest.json') {
                send(res, 200, 'application/manifest+json; charset=utf-8', await readFile(MANIFEST));
            } else if (url.pathname === '/api/v1/push' && req.method === 'GET') {
                send(res, 200, JSON_TYPE, JSON.stringify({publicKey: PUSH_PUBLIC_KEY}));
            } else if (url.pathname === '/api/v1/state') {
                send(res, 200, JSON_TYPE, JSON.stringify(FIXTURES[fixture].state));
            } else if (url.pathname === '/api/v1/chat') {
                send(res, 200, JSON_TYPE, JSON.stringify(FIXTURES[fixture].chat));
            } else if (url.pathname === '/api/v1/chat/commands' && req.method === 'GET') {
                send(res, 200, JSON_TYPE, JSON.stringify({commands: SLASH_COMMANDS}));
            } else if (url.pathname === '/api/v1/appearance' && req.method === 'GET') {
                send(res, 200, JSON_TYPE, JSON.stringify(APPEARANCE));
            } else if (url.pathname === '/api/v1/chat/attachments' && req.method === 'POST') {
                // Kept nowhere: the upload is drained and answered as WebPromptRoutes.java would.
                req.resume();
                const name = url.searchParams.get('name') ?? 'pasted';
                send(res, 201, JSON_TYPE, JSON.stringify({
                    id: `upload-${Date.now()}`,
                    name,
                    image: /\.(png|jpe?g|gif|webp)$/i.test(name)
                }));
            } else if (url.pathname === '/api/v1/files' && req.method === 'GET') {
                sendFound(res, fixtureFolder(url.searchParams.get('dir') ?? ''), 'Not a folder of the project');
            } else if (url.pathname === '/api/v1/files/search' && req.method === 'GET') {
                send(res, 200, JSON_TYPE, JSON.stringify(fixtureFileSearch(url.searchParams.get('q') ?? '')));
            } else if (url.pathname === '/api/v1/review' && req.method === 'GET') {
                send(res, 200, JSON_TYPE, JSON.stringify(FIXTURES[fixture].review));
            } else if (url.pathname === '/api/v1/review/diff' && req.method === 'GET') {
                const diff = fixtureDiff(FIXTURES[fixture], url.searchParams.get('path'),
                    url.searchParams.get('context') === 'all');
                if (diff) send(res, 200, JSON_TYPE, JSON.stringify(diff));
                else send(res, 404, JSON_TYPE, JSON.stringify({error: 'Not a changed file'}));
            } else if (url.pathname === '/api/v1/activity' && req.method === 'GET') {
                send(res, 200, JSON_TYPE, JSON.stringify(FIXTURES[fixture].activity.tools));
            } else if (url.pathname === '/api/v1/activity/session' && req.method === 'GET') {
                send(res, 200, JSON_TYPE, JSON.stringify(FIXTURES[fixture].activity.session));
            } else if (url.pathname === '/api/v1/activity/tool' && req.method === 'GET') {
                const call = fixtureToolCall(FIXTURES[fixture], url.searchParams.get('id'));
                if (call) send(res, 200, JSON_TYPE, JSON.stringify(call));
                else send(res, 404, JSON_TYPE, JSON.stringify({error: 'No such tool call'}));
            } else if (url.pathname === '/api/v1/history' && req.method === 'GET') {
                send(res, 200, JSON_TYPE, JSON.stringify(FIXTURES[fixture].history.page));
            } else if (url.pathname === '/api/v1/history/session' && req.method === 'GET') {
                sendFound(res, FIXTURES[fixture].history.sessions[url.searchParams.get('id')], 'No such session');
            } else if (url.pathname === '/api/v1/history/turn' && req.method === 'GET') {
                sendFound(res, FIXTURES[fixture].history.turns[url.searchParams.get('id')], 'No such turn');
            } else if (url.pathname === '/api/v1/settings/options' && (req.method === 'GET' || req.method === 'POST')) {
                // A pick is not kept: the options are answered as they are, as for the other actions.
                send(res, 200, JSON_TYPE, JSON.stringify(FIXTURES[fixture].settings));
            } else if (req.method === 'POST' && ACTIONS.has(url.pathname)) {
                // Accepted and ignored: nothing here changes state, so a click has no effect.
                res.writeHead(204);
                res.end();
            } else if (url.pathname === '/api/v1/events') {
                // An open stream with no events: the page shows the state from the snapshot.
                res.writeHead(200, {'Content-Type': 'text/event-stream; charset=utf-8', 'Cache-Control': 'no-store'});
                res.write(': connected\n\n');
            } else {
                send(res, 404, 'text/plain; charset=utf-8', 'Not found');
            }
        } catch (error) {
            console.error(error);
            send(res, 500, 'text/plain; charset=utf-8', 'Fixture server error. Is plugin-core/chat-ui built (npm run build)?');
        }
    });
    return {server, setFixture};
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
    const port = Number(process.env.PORT ?? 9750);
    const {server} = createFixtureServer({fixture: process.env.FIXTURE});
    server.listen(port, '127.0.0.1', () => console.log(`Fixture server: http://localhost:${port}/app/chat`));
}
