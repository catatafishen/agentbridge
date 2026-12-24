/**
 * What the chat can ask the IDE to do. Each call resolves once the IDE has accepted the request;
 * its effect arrives through the event stream like every other change.
 */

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
    if (!response.ok) throw new Error(`${url} failed: HTTP ${response.status}`);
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

    sendMessage(text: string, context: MessageContext): Promise<void> {
        return this.post(messageEndpoint(context), {text});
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
