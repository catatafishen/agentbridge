import {el} from '../dom';
import type {Choice} from '../store';
import type {ChatActions} from './actions';

/** How long a connection attempt may take before the card offers to try again. */
const CONNECT_TIMEOUT_MS = 30_000;

/** Shown in place of the message box while no agent is connected: pick one and connect it. */
export class ConnectCard {
    readonly element: HTMLElement;
    private readonly select = el('select', {id: 'connect-agent', class: 'text-input'});
    private readonly button = el('button', {type: 'submit', class: 'button'}, 'Connect');
    private readonly message = el('p', {class: 'form-error', role: 'alert'});
    private profiles: readonly Choice[] = [];
    private timer: ReturnType<typeof setTimeout> | undefined;

    constructor(private readonly actions: ChatActions) {
        this.message.hidden = true;
        const form = el('form', {class: 'connect-form'},
            el('label', {for: 'connect-agent'}, 'Agent'), this.select, this.button);
        form.addEventListener('submit', event => {
            event.preventDefault();
            this.connect();
        });
        this.element = el('section', {class: 'card', 'aria-labelledby': 'connect-title'},
            el('h2', {id: 'connect-title'}, 'No agent is connected'),
            el('p', {}, 'Connect an agent to start working. It starts in the IDE, on the computer this page is paired with.'),
            form, this.message);
    }

    update(profiles: readonly Choice[]): void {
        if (profiles === this.profiles) return;
        this.profiles = profiles;
        const selected = this.select.value;
        this.select.replaceChildren(...profiles.map(profile => el('option', {value: profile.id}, profile.name)));
        if (profiles.some(profile => profile.id === selected)) this.select.value = selected;
        this.button.disabled = profiles.length === 0;
        if (profiles.length === 0) this.say('No agents are set up. Add one in the plugin settings in the IDE.');
    }

    /** Stops waiting for an attempt, e.g. because the agent connected. */
    reset(): void {
        clearTimeout(this.timer);
        this.button.disabled = this.profiles.length === 0;
        this.button.textContent = 'Connect';
    }

    private say(text: string): void {
        this.message.textContent = text;
        this.message.hidden = false;
    }

    private connect(): void {
        if (!this.select.value) return;
        this.message.hidden = true;
        this.button.disabled = true;
        this.button.textContent = 'Connecting…';
        this.timer = setTimeout(() => {
            this.reset();
            this.say('The agent has not connected. Look in the IDE for what went wrong, then try again.');
        }, CONNECT_TIMEOUT_MS);
        this.actions.connect(this.select.value).catch((cause: unknown) => {
            console.error('[AgentBridge] connect failed', cause);
            this.reset();
            this.say('Could not reach the IDE. Check the connection and try again.');
        });
    }
}
