import {el} from '../dom';
import {type ChatActions, type MessageContext, sendLabel} from './actions';

/** Whether Enter sends. On a touch keyboard it makes a new line, as people expect there. */
export function enterSends(event: Pick<KeyboardEvent, 'key' | 'shiftKey' | 'isComposing'>, touch: boolean): boolean {
    return event.key === 'Enter' && !event.shiftKey && !event.isComposing && !touch;
}

/**
 * The message box. The same box sends a new prompt, steers a running turn, or answers the agent's
 * question; its button says which.
 */
export class Composer {
    readonly element: HTMLFormElement;
    private readonly input = el('textarea', {
        id: 'composer-input', class: 'text-input composer-input', rows: '1', autocomplete: 'off',
        placeholder: 'Message',
    });
    private readonly send = el('button', {type: 'submit', class: 'button'}, 'Send');
    private readonly stop = el('button', {type: 'button', class: 'button button-danger'}, 'Stop');
    private readonly error = el('p', {class: 'form-error', role: 'alert'});
    private context: MessageContext = {running: false, questionOpen: false};
    private busy = false;

    constructor(private readonly actions: ChatActions) {
        this.error.hidden = true;
        this.stop.hidden = true;
        this.element = el('form', {class: 'composer'},
            el('label', {class: 'visually-hidden', for: 'composer-input'}, 'Message'),
            this.input, this.stop, this.send, this.error);
        this.element.addEventListener('submit', event => {
            event.preventDefault();
            this.submit();
        });
        this.input.addEventListener('keydown', event => {
            if (!enterSends(event, matchMedia('(pointer: coarse)').matches)) return;
            event.preventDefault();
            this.submit();
        });
        this.stop.addEventListener('click', () => {
            this.stop.disabled = true;
            this.actions.stop()
                .catch((cause: unknown) => this.fail('Could not stop the agent.', cause))
                .finally(() => this.stop.disabled = false);
        });
    }

    update(context: MessageContext): void {
        this.context = context;
        this.send.textContent = sendLabel(context);
        this.stop.hidden = !context.running;
    }

    showError(message: string): void {
        this.error.textContent = message;
        this.error.hidden = false;
    }

    private fail(message: string, cause: unknown): void {
        console.error('[AgentBridge] ' + message, cause);
        this.showError(message + ' Check the connection and try again.');
    }

    private submit(): void {
        const text = this.input.value.trim();
        if (!text || this.busy) return;
        this.busy = true;
        this.send.disabled = true;
        this.error.hidden = true;
        this.actions.sendMessage(text, this.context)
            // Cleared only once accepted, so a failed send does not lose what was typed.
            .then(() => this.input.value = '')
            .catch((cause: unknown) => this.fail('Could not send the message.', cause))
            .finally(() => {
                this.busy = false;
                this.send.disabled = false;
            });
    }
}
