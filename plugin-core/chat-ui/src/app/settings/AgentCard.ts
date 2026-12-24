import {el} from '../dom';
import type {AppState} from '../store';
import {connectionSummary} from './model';

export interface AgentCardDeps {
    disconnect(): Promise<void>;

    href(appPath: string): string;
}

/** Which agent is connected, and a way to disconnect it; while none is, a pointer to Chat to connect one. */
export class AgentCard {
    readonly element: HTMLElement;
    private readonly summary = el('p', {});
    private readonly button = el('button', {type: 'button', class: 'button button-danger'}, 'Disconnect');
    private readonly connectLink: HTMLElement;
    private readonly message = el('p', {class: 'form-error', role: 'alert'});

    constructor(private readonly deps: AgentCardDeps) {
        this.connectLink = el('a', {href: deps.href('/chat')}, 'Connect one in Chat');
        this.button.addEventListener('click', () => void this.disconnect());
        this.element = el('section', {class: 'card', 'aria-labelledby': 'settings-agent'},
            el('h2', {id: 'settings-agent'}, 'Agent'),
            this.summary, this.button, this.connectLink, this.message);
    }

    update(state: AppState): void {
        this.button.hidden = !state.connected;
        this.connectLink.hidden = state.connected;
        if (state.connected) {
            this.summary.textContent = connectionSummary(state.agent, state.model, state.models)
                + (state.running ? ' It is working on a turn, which disconnecting stops.' : '');
        } else {
            this.summary.textContent = 'No agent is connected.';
            this.message.textContent = '';
            this.button.disabled = false;
            this.button.textContent = 'Disconnect';
        }
    }

    private async disconnect(): Promise<void> {
        this.message.textContent = '';
        this.button.disabled = true;
        this.button.textContent = 'Disconnecting…';
        try {
            // The card changes once the state says the agent is gone.
            await this.deps.disconnect();
        } catch (cause) {
            console.error('[AgentBridge] disconnect failed', cause);
            this.button.disabled = false;
            this.button.textContent = 'Disconnect';
            this.message.textContent = 'Could not reach the IDE. Check the connection and try again.';
        }
    }
}
