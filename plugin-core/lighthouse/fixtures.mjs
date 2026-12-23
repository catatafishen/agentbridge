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
const baseState = {project: 'demo-project', version: '0.0.0-fixture', seq: 1, model: 'model-large', models, profiles};
const noPending = {permissions: [], question: null, nudges: []};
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
        id: 'c2', type: 'tool', ts: '2026-01-05T09:00:12Z', title: 'Run tests', kind: 'execute', status: 'failed',
        description: 'LoginTest', tool: 'run_tests', denied: false, denialReason: null,
        arguments: '{"target": "LoginTest"}', result: '1 test, 0 passed, 1 failed',
    },
    {
        id: 'a1', type: 'subagent', ts: '2026-01-05T09:00:15Z', agentType: 'Explore',
        description: 'Find other uses of the system clock', status: 'complete',
        prompt: 'List every call to LocalDate.now() in the test sources.',
        result: 'Three tests read the system clock directly.',
    },
    {
        id: 't1', type: 'text', ts: '2026-01-05T09:00:30Z',
        text: 'The test compares against **local midnight**, so it only passes in your time zone.\n\n'
            + '1. Inject a `Clock` into `SessionService`.\n2. Fix the clock in the test.\n\n'
            + '```java\nClock fixed = Clock.fixed(instant, ZoneOffset.UTC);\n```\n\n'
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
        // Far in the future: the page shows the time of day, which must not depend on the run.
        deadline: Date.UTC(2099, 0, 1, 12, 0),
    },
    nudges: [{id: 'nudge-1', text: 'Use a fixed clock, not an offset one.'}],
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

const review = items => ({items, gateActive: false, seq: 1});

export const FIXTURES = {
    default: {
        state: {...baseState, connected: true, running: false},
        chat: {...emptyChat, entries: transcript},
        review: review(changedFiles),
        diffs,
    },
    running: {
        state: {...baseState, connected: true, running: true},
        chat: {...emptyChat, entries: midTurn, pending: waitingForUser},
        // A commit of the agent waits until the changes are reviewed.
        review: {...review(changedFiles), gateActive: true},
        diffs,
    },
    empty: {
        state: {...baseState, connected: true, running: false},
        chat: emptyChat,
        review: review([]),
        diffs: {},
    },
    disconnected: {
        state: {...baseState, connected: false, running: false, model: '', models: []},
        chat: emptyChat,
        review: review([]),
        diffs: {},
    },
};

/** The diff of one changed file of a fixture, or null when it has none. */
export function fixtureDiff(fixture, path) {
    const file = fixture.review.items.find(item => item.path === path);
    if (!file) return null;
    return {...file, hunks: fixture.diffs[path] ?? [], truncated: false, tooLarge: false};
}
