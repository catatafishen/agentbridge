/**
 * What a push notification says. The server sends only the kind of event, never details, because
 * push payloads pass through the browser vendor's push service; the details are on the page the
 * notification opens.
 */

export type PushKind = 'permission' | 'question' | 'done' | 'review';

export interface PushNotice {
    title: string;
    body: string;
    /** The app page that answers it. */
    url: string;
    /** Notifications with the same tag replace each other, so a device never piles them up. */
    tag: string;
}

const NOTICES: Record<PushKind, { title: string; body: string; path: string }> = {
    permission: {title: 'Permission needed', body: 'The agent waits for you to allow a tool call.', path: '/app/chat'},
    question: {title: 'The agent asks you something', body: 'Open the chat to answer.', path: '/app/chat'},
    done: {title: 'The agent is done', body: 'The turn has finished.', path: '/app/chat'},
    review: {title: 'Review needed', body: 'Agent edits wait for your review.', path: '/app/changes'},
};

/** Reads the kind from a push payload; `null` for anything this version does not know. */
export function pushKind(payload: unknown): PushKind | null {
    if (typeof payload !== 'object' || payload === null) return null;
    const kind = (payload as { kind?: unknown }).kind;
    return typeof kind === 'string' && Object.hasOwn(NOTICES, kind) ? kind as PushKind : null;
}

/**
 * The notification for an event in `project`; the project names it because several IDE
 * projects can each have a server on the same device.
 */
export function noticeFor(kind: PushKind | null, project: string): PushNotice {
    const prefix = project ? project + ': ' : '';
    if (!kind) {
        return {
            title: prefix + 'AgentBridge',
            body: 'Something in the IDE needs you.',
            url: '/app/chat',
            tag: 'agentbridge'
        };
    }
    const notice = NOTICES[kind];
    return {title: prefix + notice.title, body: notice.body, url: notice.path, tag: 'agentbridge'};
}
