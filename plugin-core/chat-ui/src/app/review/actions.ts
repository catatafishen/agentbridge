/**
 * What the Changes view can ask the IDE to do. Each call resolves once the IDE has accepted it;
 * the changed list arrives through the event stream.
 */
import {type Post, postJson} from '../chat/actions';
import type {RevertMode} from './model';

const BASE = '/api/v1/review';

/**
 * Runs an action with its buttons disabled, so it is not sent twice. `failure` says in words for
 * the user what did not work; `showError` puts it on screen, and is cleared with null first.
 */
export async function runAction(
    buttons: readonly HTMLButtonElement[],
    action: () => Promise<void>,
    failure: string,
    showError: (message: string | null) => void,
): Promise<boolean> {
    showError(null);
    for (const button of buttons) button.disabled = true;
    try {
        await action();
        return true;
    } catch (cause) {
        console.error('[AgentBridge] ' + failure, cause);
        showError(failure);
        return false;
    } finally {
        for (const button of buttons) button.disabled = false;
    }
}

export class ReviewActions {
    constructor(private readonly post: Post = postJson) {
    }

    approve(path: string): Promise<void> {
        return this.post(BASE + '/approve', {path});
    }

    unapprove(path: string): Promise<void> {
        return this.post(BASE + '/unapprove', {path});
    }

    approveAll(): Promise<void> {
        return this.post(BASE + '/approve-all', {});
    }

    /** Restores the file as it was before the agent changed it, and tells the agent why. */
    revert(path: string, reason: string, mode: RevertMode): Promise<void> {
        const trimmed = reason.trim();
        return this.post(BASE + '/revert', trimmed ? {path, reason: trimmed, mode} : {path, mode});
    }
}
