import {el} from '../dom';
import type {SessionOption} from './model';
import type {SettingsApi} from './SettingsApi';

/**
 * When the options must be read again: the agent connected, disconnected or switched, or its model
 * changed (effort is kept per model, and the levels differ between models).
 */
export function optionsKey(state: { connected: boolean; agent: string; model: string }): string {
    return state.connected ? `${state.agent}\n${state.model}` : '';
}

/** The connected agent's session options (effort, mode, autopilot), as the chat toolbar's options menu offers them. */
export class OptionsCard {
    readonly element: HTMLElement;
    private readonly lead = el('p', {class: 'detail-note'});
    private readonly fields = el('div', {class: 'settings-options'});
    private readonly message = el('p', {class: 'form-error', role: 'alert'});
    private key: string | null = null;
    private loading: Promise<void> = Promise.resolve();
    private requestId = 0;

    constructor(private readonly api: Pick<SettingsApi, 'options' | 'select'>) {
        this.element = el('section', {class: 'card', 'aria-labelledby': 'settings-options'},
            el('h2', {id: 'settings-options'}, 'Agent options'), this.lead, this.fields, this.message);
    }

    /**
     * Reads the options again when {@link optionsKey} changed; resolves once they are shown, or
     * once it is clear there are none to show.
     */
    update(state: { connected: boolean; agent: string; model: string }): Promise<void> {
        const key = optionsKey(state);
        // The same options are already shown or on their way.
        if (key === this.key) return this.loading;
        this.key = key;
        this.loading = this.load(state.connected);
        return this.loading;
    }

    private async load(connected: boolean): Promise<void> {
        const request = ++this.requestId;
        this.message.textContent = '';
        if (!connected) {
            this.fields.replaceChildren();
            this.lead.textContent = 'Connect an agent to see its options.';
            return;
        }
        try {
            const options = await this.api.options();
            if (request === this.requestId) this.show(options);
        } catch (cause) {
            if (request !== this.requestId) return;
            console.error('[AgentBridge] could not load the agent options', cause);
            // Read again on the next change, or when the view opens again.
            this.key = null;
            this.fields.replaceChildren();
            this.lead.textContent = '';
            this.message.textContent = 'Could not load the agent’s options. Check the connection and try again.';
        }
    }

    /** Forgets what was read, so the next update reads the options again. */
    reset(): void {
        this.key = null;
    }

    private show(options: readonly SessionOption[]): void {
        this.lead.textContent = options.length === 0
            ? 'This agent has no options to set.'
            : 'They apply to the running session and are kept for the next one, as in the IDE.';
        this.fields.replaceChildren(...options.map(option => this.field(option)));
    }

    private field(option: SessionOption): HTMLElement {
        const id = 'option-' + option.key;
        const select = el('select', {id, class: 'text-input'},
            ...option.values.map(value => el('option', {value: value.id}, value.label)));
        select.value = option.current;
        select.addEventListener('change', () => void this.select(option, select));
        return el('div', {class: 'settings-field'}, el('label', {for: id}, option.label), select);
    }

    private async select(option: SessionOption, select: HTMLSelectElement): Promise<void> {
        this.message.textContent = '';
        select.disabled = true;
        const request = ++this.requestId;
        try {
            const options = await this.api.select(option.key, select.value);
            if (request === this.requestId) this.show(options);
        } catch (cause) {
            console.error('[AgentBridge] could not set an agent option', cause);
            select.value = option.current;
            select.disabled = false;
            this.message.textContent = `Could not change ${option.label}. Check that the agent is still connected, then try again.`;
        }
    }
}
