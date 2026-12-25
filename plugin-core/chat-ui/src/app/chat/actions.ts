/**
 * What the chat can ask the IDE to do. Each call resolves once the IDE has accepted the request;
 * its effect arrives through the event stream like every other change.
 */

import {HttpError} from '../http';

export type PermissionChoice = 'deny' | 'once' | 'session' | 'always';

export type Post = (url: string, body: unknown) => Promise<void>;

/** Sends a JSON body; rejects unless the server accepted it. */
export async function postJson(
    url: string,
    body: unknown,
    send: (url: string, init: RequestInit) => Promise<Response> = (u, init) => fetch(u, init),
    onUnauthorized: () => void = () => location.assign('/pair'),
): Promise<void> {
    const response = await send(url, {
        method: 'POST',
        headers: {'Content-Type': 'application/json'},
        body: JSON.stringify(body),
    });
    if (response.status === 401) {
        onUnauthorized();
        throw new Error('This device is no longer paired');
    }
    if (!response.ok) throw await HttpError.of(url, response);
}

export interface MessageContext {
    /** Whether the agent is working on a turn. */
    readonly running: boolean;
    /** Whether the agent is waiting for an answer to a question. */
    readonly questionOpen: boolean;
}

/**
 * Where typed text goes. While the agent works it steers the running turn, and while a question
 * is open it answers that question; the IDE decides which of the two from the same request.
 */
export function messageEndpoint(context: MessageContext): '/prompt' | '/nudge' {
    return context.running || context.questionOpen ? '/nudge' : '/prompt';
}

/** What the send button says for the same decision as {@link messageEndpoint}. */
export function sendLabel(context: MessageContext): string {
    if (context.questionOpen) return 'Answer';
    return context.running ? 'Steer' : 'Send';
}

export class ChatActions {
    constructor(private readonly post: Post = postJson) {
    }

    /**
     * Sends typed text where {@link messageEndpoint} says. Attachments, by upload id, and project
     * files, by path, go only with a new prompt: steering a turn or answering a question takes
     * text alone.
     */
    sendMessage(text: string, context: MessageContext, attachments: readonly string[] = [],
                files: readonly string[] = []): Promise<void> {
        const endpoint = messageEndpoint(context);
        if (endpoint !== '/prompt') return this.post(endpoint, {text});
        return this.post(endpoint, {
            text,
            ...(attachments.length > 0 && {attachments}),
            ...(files.length > 0 && {files}),
        });
    }

    stop(): Promise<void> {
        return this.post('/stop', {});
    }

    answerPermission(reqId: string, response: PermissionChoice): Promise<void> {
        return this.post('/permission', {reqId, response});
    }

    cancelNudge(id: string): Promise<void> {
        return this.post('/cancel-nudge', {id});
    }

    /** Sends `text` when the current turn ends, as the IDE's Queue does; at once if none runs. */
    queueMessage(text: string): Promise<void> {
        return this.post('/queue', {text});
    }

    /** Takes a queued message back so it is not sent. */
    cancelQueued(id: string): Promise<void> {
        return this.post('/cancel-queued', {id});
    }

    /** Presses the open question's action button at `index`; the IDE runs its tool. */
    runQuestionAction(reqId: string, index: number): Promise<void> {
        return this.post('/question-action', {reqId, index});
    }

    connect(profileId: string): Promise<void> {
        return this.post('/connect', {profileId});
    }

    /** Stops the connected agent, as the IDE's Disconnect does; a running turn ends with it. */
    disconnect(): Promise<void> {
        return this.post('/disconnect', {});
    }

    selectModel(modelId: string): Promise<void> {
        return this.post('/set-model', {modelId});
    }
}
