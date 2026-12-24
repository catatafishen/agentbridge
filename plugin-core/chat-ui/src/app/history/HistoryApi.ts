/**
 * Reads earlier sessions and resumes one. History only changes when a turn ends, so nothing is
 * streamed: each view asks when it is shown.
 */
import {type Post, postJson} from '../chat/actions';
import {getJson, type GetJsonDeps} from '../http';
import {
    parseSessionDetail,
    parseSessionPage,
    parseTurnTranscript,
    searchUrl,
    type SessionDetail,
    type SessionPage,
    type SessionQuery,
    type TurnTranscript,
} from './model';

const NO_PAGE: SessionPage = {sessions: [], hasMore: false, branches: []};

export class HistoryApi {
    constructor(readonly deps: GetJsonDeps, private readonly post: Post = postJson) {
    }

    /**
     * Connects the agent with this profile, continuing the session. Resolves once the IDE has
     * accepted; the connection itself arrives through the event stream. Rejects while an agent is
     * connected.
     */
    resume(sessionId: string, profileId: string): Promise<void> {
        return this.post('/api/v1/history/resume', {sessionId, profileId});
    }

    /** One page of sessions; rejects when they cannot be read. */
    async search(query: SessionQuery, offset = 0): Promise<SessionPage> {
        const body = await getJson(this.deps, searchUrl(query, offset));
        return body === null ? NO_PAGE : parseSessionPage(body);
    }

    /** One session with its turns, or null when there is no such session. */
    async session(id: string): Promise<SessionDetail | null> {
        const body = await getJson(this.deps, '/api/v1/history/session?id=' + encodeURIComponent(id));
        return body === null ? null : parseSessionDetail(body);
    }

    /** One turn's transcript, or null when there is no such turn. */
    async turn(id: string): Promise<TurnTranscript | null> {
        const body = await getJson(this.deps, '/api/v1/history/turn?id=' + encodeURIComponent(id));
        return body === null ? null : parseTurnTranscript(body);
    }
}
