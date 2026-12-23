/**
 * Canned server states. Each one is what `GET /api/v1/state` answers while that fixture is
 * selected, so a view can be opened in a known state without an IDE or a running agent.
 *
 * Add a fixture when a view needs a state that the existing ones do not cover, and reference it
 * from views.json.
 */
const base = {project: 'demo-project', version: '0.0.0-fixture', seq: 1};

export const FIXTURES = {
    default: {...base, connected: true, running: false},
    running: {...base, connected: true, running: true},
    disconnected: {...base, connected: false, running: false},
};
