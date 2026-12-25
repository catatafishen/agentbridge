/**
 * Canned server states. Each fixture holds what `GET /api/v1/state` and `GET /api/v1/chat` answer
 * while it is selected, so a view can be opened in a known state without an IDE or a running
 * agent.
 *
 * Add a fixture when a view needs a state that the existing ones do not cover, and reference it
 * from views.json.
 */
const models = [
    {id: 'model-large', name: 'Large'},
    {id: 'model-small', name: 'Small'},
];
const profiles = [
    {id: 'claude', name: 'Claude Code'},
    {id: 'copilot', name: 'GitHub Copilot'},
];
const baseState = {
    project: 'demo-project', version: '0.0.0-fixture', seq: 1, agent: 'Claude Code', model: 'model-large', models,
    profiles, context: {used: 46_000, size: 200_000},
};
const noPending = {permissions: [], question: null, nudges: [], queued: []};
const emptyChat = {entries: [], truncated: false, pending: noPending, seq: 1};

/** A finished turn with one of everything the transcript draws. */
const transcript = [
    {id: 's1', type: 'separator', ts: '2026-01-05T09:00:00Z', agent: 'Claude Code'},
    {
        id: 'p1', type: 'prompt', ts: '2026-01-05T09:00:05Z',
        text: 'Why does the login test fail on CI but pass locally?',
        files: [{name: 'LoginTest.java', path: 'src/test/java/demo/LoginTest.java', line: 42}],
    },
    {id: 'k1', type: 'thinking', ts: '2026-01-05T09:00:06Z', text: 'The test depends on the clock. CI runs in UTC.'},
    {
        id: 'c1', type: 'tool', ts: '2026-01-05T09:00:08Z', title: 'Read file', kind: 'read', status: 'complete',
        description: 'src/test/java/demo/LoginTest.java', tool: 'read_file', denied: false, denialReason: null,
        arguments: '{"path": "src/test/java/demo/LoginTest.java"}',
        result: '@Test\nvoid sessionExpiresAtMidnight() {\n    assertEquals(expected, session.expiry());\n}',
    },
    {
        // A question the agent asked and its answer: drawn as two bubbles, as the IDE does.
        id: 'q1', type: 'tool', ts: '2026-01-05T09:00:10Z', title: 'prompt_user', kind: 'other', status: 'complete',
        description: null, tool: 'prompt_user', denied: false, denialReason: null,
        arguments: '{"question": "Should the session end at midnight **UTC** or in the user\'s own time zone?"}',
        result: 'In the user\'s own time zone',
    },
    {
        id: 'c2', type: 'tool', ts: '2026-01-05T09:00:12Z', title: 'Run tests', kind: 'execute', status: 'failed',
        description: 'LoginTest', tool: 'run_tests', denied: false, denialReason: null,
        arguments: '{"target": "LoginTest"}', result: '1 test, 0 passed, 1 failed',
    },
    {
        // Run by the agent itself rather than through the plugin: no `tool`.
        id: 'c4', type: 'tool', ts: '2026-01-05T09:00:13Z', title: 'Bash: git log -1 --format=%cd', kind: 'execute',
        status: 'complete', description: null, tool: null, denied: false, denialReason: null,
        arguments: '{"command": "git log -1 --format=%cd"}', result: 'Mon Jan 5 08:12:44 2026 +0200',
    },
    {
        id: 'a1', type: 'subagent', ts: '2026-01-05T09:00:15Z', agentType: 'Explore',
        description: 'Find other uses of the system clock', status: 'complete',
        prompt: 'List every call to LocalDate.now() in the test sources.',
        result: 'Three tests read the system clock directly.',
        children: [
            {
                id: 'a1-c1', type: 'tool', ts: '2026-01-05T09:00:16Z', title: 'Search text', kind: 'search',
                status: 'complete', description: 'LocalDate.now()', tool: 'search_text', denied: false,
                denialReason: null, arguments: '{"query": "LocalDate.now()"}', result: '3 matches',
            },
            {id: 'a1-c2', type: 'text', ts: '2026-01-05T09:00:20Z', text: 'Three tests read the system clock.'},
        ],
    },
    {
        id: 't1', type: 'text', ts: '2026-01-05T09:00:30Z',
        text: 'The test compares against **local midnight**, so it only passes in your time zone.\n\n'
            + '1. Inject a `Clock` into `SessionService`.\n2. Fix the clock in the test.\n\n'
            + '```java\nClock fixed = Clock.fixed(instant, ZoneOffset.UTC);\n```\n\n'
            + '| Test | Reads the clock |\n|---|---|\n| LoginTest | yes |\n| SessionTest | yes |\n\n'
            + 'See https://example.com/clock for background.',
    },
    {
        id: 'n1', type: 'nudge', ts: '2026-01-05T09:00:40Z', text: 'Keep the public API unchanged.', source: 'human',
    },
    {
        id: 'p1-stats', type: 'stats', ts: '2026-01-05T09:01:00Z', durationMs: 55000, inputTokens: 18400,
        outputTokens: 950, costUsd: 0.12, toolCalls: 2, linesAdded: 14, linesRemoved: 3, model: 'Large',
    },
];

const midTurn = [
    ...transcript,
    {id: 'p2', type: 'prompt', ts: '2026-01-05T09:05:00Z', text: 'Apply the fix.', files: []},
    {
        id: 'c3', type: 'tool', ts: '2026-01-05T09:05:04Z', title: 'Edit file', kind: 'edit', status: 'running',
        description: 'src/main/java/demo/SessionService.java', tool: 'edit_text', denied: false,
        denialReason: null, arguments: '{"path": "src/main/java/demo/SessionService.java"}', result: null,
    },
];

const waitingForUser = {
    permissions: [{
        reqId: 'perm-1', tool: 'Run command',
        description: './gradlew test --tests demo.LoginTest',
    }],
    question: {
        reqId: 'q-1', question: 'Should the clock also be injected into `AuditLog`?',
        options: [{label: 'Yes', text: 'Yes'}, {label: 'No, only SessionService', text: 'No, only SessionService'}],
        actions: [{label: 'Run the tests first', tool: 'run_tests', style: 'primary'}],
        // Far in the future: the page shows the time of day, which must not depend on the run.
        deadline: Date.UTC(2099, 0, 1, 12, 0),
    },
    nudges: [{id: 'nudge-1', text: 'Use a fixed clock, not an offset one.'}],
    queued: [{id: 'queued-1', text: 'Then update the changelog.'}],
};

/** The files the agent changed while fixing the login test. */
const changedFiles = [
    {
        path: 'src/main/java/demo/SessionService.java', status: 'modified', approved: false,
        linesAdded: 6, linesRemoved: 2, lastEdited: Date.UTC(2026, 0, 5, 9, 5, 10),
    },
    {
        path: 'src/test/java/demo/LoginTest.java', status: 'modified', approved: true,
        linesAdded: 4, linesRemoved: 1, lastEdited: Date.UTC(2026, 0, 5, 9, 5, 20),
    },
    {
        path: 'src/test/java/demo/FixedClocks.java', status: 'added', approved: false,
        linesAdded: 12, linesRemoved: 0, lastEdited: Date.UTC(2026, 0, 5, 9, 5, 30),
    },
    {
        path: 'docs/clock-notes.md', status: 'deleted', approved: false,
        linesAdded: 0, linesRemoved: 9, lastEdited: Date.UTC(2026, 0, 5, 9, 5, 40),
    },
];

/** Diff hunks by path, as `GET /api/v1/review/diff` sends them. Files without one have no diff. */
const diffs = {
    'src/main/java/demo/SessionService.java': [{
        oldStart: 12, newStart: 12, lines: [
            ' public final class SessionService {',
            '-    private final Instant now = Instant.now();',
            '+    private final Clock clock;',
            '+',
            '+    public SessionService(Clock clock) {',
            '+        this.clock = clock;',
            '+    }',
            ' ',
            '     public Instant expiry() {',
            '-        return now.truncatedTo(ChronoUnit.DAYS).plus(1, ChronoUnit.DAYS);',
            '+        return LocalDate.now(clock).plusDays(1).atStartOfDay(clock.getZone()).toInstant();',
            '     }',
            ' }',
        ],
    }],
};

/**
 * The unchanged lines before each diff's first hunk, which `?context=all` adds; each diff ends
 * the file, so its whole file is these lines and its one hunk.
 */
const unchangedHeads = {
    'src/main/java/demo/SessionService.java': [
        'package demo;',
        '',
        'import java.time.Clock;',
        'import java.time.Instant;',
        'import java.time.LocalDate;',
        'import java.time.temporal.ChronoUnit;',
        '',
        '/**',
        ' * When a signed-in session ends: at the first midnight after it starts.',
        ' */',
        '@SuppressWarnings("unused")',
    ],
};

const review = items => ({items, gateActive: false, seq: 1});

const at = seconds => Date.UTC(2026, 0, 5, 9, 0, seconds);
/** Recent tool calls by id, with their input and output, as `GET /api/v1/activity/tool` sends them. */
const toolCalls = [
    {
        id: 1, title: 'Read file', tool: 'read_file', kind: 'read', status: 'complete', started: at(8),
        durationMs: 42, hooks: 0, input: '{"path": "src/test/java/demo/LoginTest.java"}', originalInput: null,
        output: '@Test\nvoid sessionExpiresAtMidnight() {\n    assertEquals(expected, session.expiry());\n}',
        hookStages: [],
    },
    {
        id: 2, title: 'Run tests', tool: 'run_tests', kind: 'execute', status: 'failed', started: at(12),
        durationMs: 8300, hooks: 1, input: '{"target": "LoginTest"}', originalInput: null,
        output: '1 test, 0 passed, 1 failed',
        hookStages: [{trigger: 'pre', script: 'check-tests.js', outcome: 'allowed', durationMs: 12}],
    },
];
const runningCall = {
    id: 3, title: 'Edit file', tool: 'edit_text', kind: 'edit', status: 'running', started: at(54), hooks: 0,
    input: '{"path": "src/main/java/demo/SessionService.java"}', originalInput: null, output: '', hookStages: [],
};
/** A call as the list sends it: without its input, output and hook stages. */
const summary = call => ({
    id: call.id, title: call.title, tool: call.tool, kind: call.kind, status: call.status, started: call.started,
    durationMs: call.durationMs, hooks: call.hooks,
});

/** The agent's session directory while it fixes the login test. */
const session = {
    available: true,
    plan: {
        markdown: '# Fix the login test\n\n- [x] Find why it depends on the time zone\n'
            + '- [ ] Inject a `Clock` into `SessionService`\n- [ ] Fix the clock in the test',
        truncated: false, done: 1, total: 3,
    },
    todos: [
        {id: 'clock', title: 'Inject a Clock', description: 'SessionService only', status: 'in_progress'},
        {id: 'test', title: 'Fix the clock in LoginTest', status: 'pending'},
        {id: 'cause', title: 'Find the cause', status: 'done'},
    ],
    files: [
        {path: 'plan.md', size: 214, modified: at(20)},
        {path: 'files/clock-calls.txt', size: 3400, modified: at(18)},
    ],
    filesTruncated: false,
};
const noSession = {available: false, todos: [], files: [], filesTruncated: false};

const day = (date, hours, minutes = 0) => Date.UTC(2026, 0, date, hours, minutes);
/** Earlier sessions, as `GET /api/v1/history` lists them. The first is the one the chat continues. */
const sessions = [
    {
        id: 'sess-login', label: 'Why does the login test fail on CI but pass locally?', agent: 'Claude Code',
        started: day(5, 9), lastActivity: day(5, 9, 6), turns: 2, linesAdded: 14, linesRemoved: 3,
        branches: ['fix/login-clock'], commits: [{hash: '3f9c2e1a7b', message: 'Inject a clock into SessionService'}],
        commitCount: 1, current: true,
    },
    {
        id: 'sess-docs', label: 'Write the release notes for 1.230', agent: 'GitHub Copilot',
        started: day(3, 15), lastActivity: day(3, 16, 20), turns: 4, linesAdded: 120, linesRemoved: 18,
        branches: ['main'], commits: [], commitCount: 0, current: false,
    },
    {
        id: 'sess-perf', label: 'Find what makes indexing slow on large projects', agent: 'Claude Code',
        started: day(2, 10), lastActivity: day(2, 11, 45), turns: 7, linesAdded: 0, linesRemoved: 0,
        branches: [], commits: [], commitCount: 0, current: false,
    },
];
const sessionDetails = {
    'sess-login': {
        id: 'sess-login', label: sessions[0].label, agent: 'Claude Code', started: day(5, 9),
        lastActivity: day(5, 9, 6), current: true,
        turns: [
            {
                id: 'turn-1', prompt: 'Why does the login test fail on CI but pass locally?', started: day(5, 9),
                branch: 'fix/login-clock', commits: [], linesAdded: 0, linesRemoved: 0,
            },
            {
                id: 'turn-2', prompt: 'Apply the fix.', started: day(5, 9, 5), branch: 'fix/login-clock',
                commits: [{hash: '3f9c2e1a7b', message: 'Inject a clock into SessionService'}],
                linesAdded: 14, linesRemoved: 3,
            },
        ],
    },
};
const turnTranscripts = {
    'turn-1': {entries: transcript.filter(entry => entry.type !== 'separator'), truncated: false},
    'turn-2': {entries: midTurn.slice(transcript.length), truncated: false},
};
const history = list => ({
    page: {sessions: list, hasMore: false, branches: ['fix/login-clock', 'main']},
    sessions: sessionDetails,
    turns: turnTranscripts,
});

/** The connected agent's options, as `GET /api/v1/settings/options` lists them. */
const settings = {
    options: [
        {
            key: 'effort', label: 'Effort', current: 'high',
            values: [{id: '', label: 'Default'}, {id: 'low', label: 'Low'}, {id: 'medium', label: 'Medium'},
                {id: 'high', label: 'High'}],
        },
        {
            key: 'mode', label: 'Mode', current: 'agent',
            values: [{id: 'agent', label: 'Agent'}, {id: 'plan', label: 'Plan'}, {id: 'ask', label: 'Ask'}],
        },
    ],
};

const activity = (calls, sessionContent) => ({
    tools: {tools: calls.map(summary), seq: 1},
    calls,
    session: sessionContent
});

export const FIXTURES = {
    default: {
        state: {...baseState, connected: true, running: false},
        chat: {...emptyChat, entries: transcript},
        review: review(changedFiles),
        diffs,
        activity: activity(toolCalls, session),
        history: history(sessions),
        settings,
    },
    running: {
        state: {...baseState, connected: true, running: true},
        chat: {...emptyChat, entries: midTurn, pending: waitingForUser},
        // A commit of the agent waits until the changes are reviewed.
        review: {...review(changedFiles), gateActive: true},
        diffs,
        activity: activity([...toolCalls, runningCall], session),
        history: history(sessions),
        settings,
    },
    empty: {
        state: {...baseState, connected: true, running: false},
        chat: emptyChat,
        review: review([]),
        diffs: {},
        activity: activity([], {...session, plan: undefined, todos: [], files: []}),
        history: history([]),
        settings,
    },
    disconnected: {
        state: {...baseState, connected: false, agent: '', running: false, model: '', models: []},
        chat: emptyChat,
        review: review([]),
        diffs: {},
        activity: activity([], noSession),
        history: history([]),
        settings: {options: []},
    },
};

/** One recent call of a fixture with its input and output, or null when it has none by that id. */
export function fixtureToolCall(fixture, id) {
    return fixture.activity.calls.find(call => String(call.id) === id) ?? null;
}

/** The demo project's files, as IdeProjectFiles.java shows them, for the explorer at /chat/files. */
const PROJECT_FILES = [
    'README.md', 'build.gradle.kts', 'settings.gradle.kts', 'docs/ARCHITECTURE.md',
    'src/main/java/demo/SessionService.java', 'src/main/java/demo/LoginController.java',
    'src/main/java/demo/Clock.java', 'src/main/resources/application.properties',
    'src/test/java/demo/LoginTest.java', 'src/test/java/demo/SessionServiceTest.java',
];

const fileEntry = (path, directory) => ({name: path.slice(path.lastIndexOf('/') + 1), path, directory});

/** The folder at `dir` as `GET /api/v1/files` sends it, or null when the project has no such folder. */
export function fixtureFolder(dir) {
    const prefix = dir === '' ? '' : dir + '/';
    if (dir !== '' && !PROJECT_FILES.some(file => file.startsWith(prefix))) return null;
    const folders = new Set();
    const files = [];
    for (const file of PROJECT_FILES.filter(path => path.startsWith(prefix))) {
        const rest = file.slice(prefix.length);
        const slash = rest.indexOf('/');
        if (slash < 0) files.push(fileEntry(file, false));
        else folders.add(prefix + rest.slice(0, slash));
    }
    const byName = (a, b) => a.name.localeCompare(b.name, 'en', {sensitivity: 'base'});
    const entries = [...[...folders].map(path => fileEntry(path, true)).sort(byName), ...files.sort(byName)];
    return {root: 'demo', dir, entries, truncated: false};
}

/** The files whose name contains `query`, as `GET /api/v1/files/search` sends them. */
export function fixtureFileSearch(query) {
    const lower = query.toLowerCase();
    const results = PROJECT_FILES.filter(path => fileEntry(path).name.toLowerCase().includes(lower))
        .map(path => fileEntry(path, false));
    return {query, results};
}

/**
 * The diff of one changed file of a fixture, or null when it has none; with `whole`, every line
 * of the file in one hunk, as `WebDiffBuilder` sends it for `?context=all`.
 */
export function fixtureDiff(fixture, path, whole = false) {
    const file = fixture.review.items.find(item => item.path === path);
    if (!file) return null;
    const hunks = fixture.diffs[path] ?? [];
    const head = (unchangedHeads[path] ?? []).map(line => ' ' + line);
    const lines = hunks.flatMap(hunk => hunk.lines);
    const count = side => head.length + lines.filter(line => line.charAt(0) !== side).length;
    return {
        ...file,
        hunks: whole && hunks.length > 0 ? [{oldStart: 1, newStart: 1, lines: [...head, ...lines]}] : hunks,
        truncated: false,
        tooLarge: false,
        oldLineCount: count('+'),
        newLineCount: count('-'),
    };
}
