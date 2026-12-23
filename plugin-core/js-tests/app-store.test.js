import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {AppStore, parseState} from '../chat-ui/src/app/store.ts';
import {describeStatus} from '../chat-ui/src/app/components/AppShell.ts';
import {unpairDevice} from '../chat-ui/src/app/views/MoreView.ts';

const STATE = {project: 'demo', version: '1.2.3', connected: true, running: false};

function jsonResponse(status, body) {
    return {status, ok: status >= 200 && status < 300, json: async () => body};
}

class FakeEventSource {
    constructor(url) {
        this.url = url;
        this.readyState = 0;
        this.listeners = {};
        this.closed = false;
        this.onopen = null;
        this.onerror = null;
    }

    addEventListener(type, listener) {
        this.listeners[type] = listener;
    }

    emit(type, data) {
        this.listeners[type]({data: JSON.stringify(data)});
    }

    close() {
        this.closed = true;
    }
}

function createStore(responses) {
    const sources = [];
    const onUnauthorized = vi.fn();
    const fetch = vi.fn(async () => responses.shift());
    const store = new AppStore({
        fetch,
        openEvents: url => {
            const source = new FakeEventSource(url);
            sources.push(source);
            return source;
        },
        onUnauthorized,
    });
    return {store, sources, onUnauthorized, fetch};
}

describe('parseState', () => {
    it('accepts a complete state and drops unknown fields', () => {
        expect(parseState({...STATE, seq: 7})).toEqual(STATE);
    });

    it('rejects a state with a missing or mistyped field', () => {
        expect(() => parseState({...STATE, running: 'yes'})).toThrow(/Malformed app state/);
        expect(() => parseState(null)).toThrow(/Malformed app state/);
    });
});

describe('AppStore', () => {
    beforeEach(() => {
        vi.useFakeTimers();
        vi.spyOn(console, 'error').mockImplementation(() => {
        });
    });

    afterEach(() => {
        vi.useRealTimers();
        vi.restoreAllMocks();
    });

    it('loads the snapshot, then follows events from the snapshot position', async () => {
        const {store, sources} = createStore([jsonResponse(200, {...STATE, seq: 41})]);
        await store.connect();
        expect(store.get().state).toEqual(STATE);
        expect(sources[0].url).toBe('/api/v1/events?from=41');
    });

    it('is live once the stream opens and applies state events', async () => {
        const {store, sources} = createStore([jsonResponse(200, {...STATE, seq: 1})]);
        await store.connect();
        expect(store.get().link).toBe('connecting');
        sources[0].onopen();
        expect(store.get().link).toBe('live');
        sources[0].emit('state', {...STATE, running: true});
        expect(store.get().state.running).toBe(true);
    });

    it('goes to the pairing page when the device is no longer recognised', async () => {
        const {store, sources, onUnauthorized} = createStore([jsonResponse(401, {})]);
        await store.connect();
        expect(onUnauthorized).toHaveBeenCalledOnce();
        expect(sources).toHaveLength(0);
    });

    it('shows offline and retries when the snapshot cannot be loaded', async () => {
        const {store, fetch} = createStore([jsonResponse(500, {}), jsonResponse(200, {...STATE, seq: 1})]);
        await store.connect();
        expect(store.get().link).toBe('offline');
        await vi.advanceTimersByTimeAsync(5000);
        expect(fetch).toHaveBeenCalledTimes(2);
        expect(store.get().state).toEqual(STATE);
    });

    it('reloads the snapshot when the server says the stream position is gone', async () => {
        const {store, sources} = createStore([
            jsonResponse(200, {...STATE, seq: 1}),
            jsonResponse(200, {...STATE, connected: false, seq: 900}),
        ]);
        await store.connect();
        sources[0].emit('reset', {});
        await vi.runAllTicks();
        await Promise.resolve();
        await vi.waitFor(() => expect(sources).toHaveLength(2));
        expect(sources[0].closed).toBe(true);
        expect(sources[1].url).toBe('/api/v1/events?from=900');
        expect(store.get().state.connected).toBe(false);
    });

    it('keeps the stream on a transient error but reloads once the browser gives up', async () => {
        const {store, sources, fetch} = createStore([
            jsonResponse(200, {...STATE, seq: 1}),
            jsonResponse(200, {...STATE, seq: 2}),
        ]);
        await store.connect();
        sources[0].readyState = 0;
        sources[0].onerror();
        expect(store.get().link).toBe('offline');
        await vi.advanceTimersByTimeAsync(5000);
        expect(fetch).toHaveBeenCalledTimes(1);

        sources[0].readyState = 2;
        sources[0].onerror();
        await vi.advanceTimersByTimeAsync(5000);
        expect(fetch).toHaveBeenCalledTimes(2);
    });

    it('gives a new subscriber the current snapshot immediately', () => {
        const {store} = createStore([]);
        const listener = vi.fn();
        store.subscribe(listener);
        expect(listener).toHaveBeenCalledWith({state: null, link: 'connecting'});
    });
});

describe('describeStatus', () => {
    it('a lost link takes precedence over the agent state', () => {
        expect(describeStatus({state: {...STATE, running: true}, link: 'offline'}))
            .toEqual({label: 'Reconnecting…', tone: 'error'});
    });

    it('is "connecting" until the first snapshot arrives', () => {
        expect(describeStatus({state: null, link: 'live'}).label).toBe('Connecting…');
        expect(describeStatus({state: STATE, link: 'connecting'}).label).toBe('Connecting…');
    });

    it('no agent takes precedence over running', () => {
        expect(describeStatus({state: {...STATE, connected: false, running: true}, link: 'live'}).label)
            .toBe('No agent connected');
    });

    it('distinguishes a working agent from an idle one', () => {
        expect(describeStatus({state: {...STATE, running: true}, link: 'live'}).tone).toBe('busy');
        expect(describeStatus({state: STATE, link: 'live'})).toEqual({label: 'Agent ready', tone: 'ok'});
    });
});

describe('unpairDevice', () => {
    it('leaves for the pairing page after the server forgets the device', async () => {
        const leave = vi.fn();
        await unpairDevice(async () => jsonResponse(204, null), leave);
        expect(leave).toHaveBeenCalledOnce();
    });

    it('also leaves when the server already did not recognise the device', async () => {
        const leave = vi.fn();
        await unpairDevice(async () => jsonResponse(401, null), leave);
        expect(leave).toHaveBeenCalledOnce();
    });

    it('stays and reports when unpairing failed', async () => {
        const leave = vi.fn();
        await expect(unpairDevice(async () => jsonResponse(500, null), leave)).rejects.toThrow(/HTTP 500/);
        expect(leave).not.toHaveBeenCalled();
    });
});
