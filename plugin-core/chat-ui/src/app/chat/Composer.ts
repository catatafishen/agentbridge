import {el} from '../dom';
import {HttpError} from '../http';
import {type ChatActions, type MessageContext, messageEndpoint, sendLabel} from './actions';
import {AttachmentApi} from './attachments';
import {AttachmentTray, type Uploader} from './AttachmentTray';
import {CommandApi} from './commands';
import type {FileReferences} from '../files/model';
import {ReferenceTray} from './ReferenceTray';
import {type CommandSource, SlashCompletion} from './SlashCompletion';

/** Whether Enter sends. On a touch keyboard it makes a new line, as people expect there. */
export function enterSends(event: Pick<KeyboardEvent, 'key' | 'shiftKey' | 'isComposing'>, touch: boolean): boolean {
    return event.key === 'Enter' && !event.shiftKey && !event.isComposing && !touch;
}

/** Whether the box offers to queue its text for after the turn: only while a turn runs and no question waits. */
export function canQueue(context: MessageContext): boolean {
    return context.running && !context.questionOpen;
}

/** Whether files can go with the text: only a new prompt takes them. */
export function canAttach(context: MessageContext): boolean {
    return messageEndpoint(context) === '/prompt';
}

/** The IDE's reply means the attachments it was given are gone and must be picked again. */
const GONE = 410;

/**
 * The message box. The same box sends a new prompt, steers a running turn, or answers the agent's
 * question; its button says which. While a turn runs, Queue keeps the text for when it ends. A new
 * prompt can take files, picked with Attach.
 */
export class Composer {
    readonly element: HTMLFormElement;
    private readonly input = el('textarea', {
        id: 'composer-input', class: 'text-input composer-input', rows: '1', autocomplete: 'off',
        placeholder: 'Message',
    });
    private readonly send = el('button', {type: 'submit', class: 'button'}, 'Send');
    private readonly stop = el('button', {type: 'button', class: 'button button-danger'}, 'Stop');
    private readonly queue = el('button', {
        type: 'button', class: 'button button-quiet', title: 'Send when this turn ends',
    }, 'Queue');
    private readonly error = el('p', {class: 'form-error', role: 'alert'});
    private readonly completion: SlashCompletion;
    private readonly tray: AttachmentTray;
    private readonly referenceTray: ReferenceTray | null;
    private context: MessageContext = {running: false, questionOpen: false};
    private busy = false;

    constructor(
        private readonly actions: ChatActions,
        commands: CommandSource = new CommandApi(),
        uploader: Uploader = new AttachmentApi(),
        /** The project files to reference, and how to open the explorer that picks them. */
        private readonly files: { readonly references: FileReferences; readonly open: () => void } | null = null,
    ) {
        this.error.hidden = true;
        this.stop.hidden = true;
        this.queue.hidden = true;
        this.completion = new SlashCompletion(this.input, commands);
        this.tray = new AttachmentTray(uploader);
        this.referenceTray = files ? new ReferenceTray(files.references, files.open) : null;
        this.element = el('form', {class: 'composer'},
            this.referenceTray?.element ?? '', this.tray.element,
            el('label', {class: 'visually-hidden', for: 'composer-input'}, 'Message'),
            el('div', {class: 'composer-field'}, this.completion.element, this.input),
            this.referenceTray?.button ?? '', this.tray.button,
            this.stop, this.queue, this.send, this.error, this.tray.picker);
        this.element.addEventListener('submit', event => {
            event.preventDefault();
            this.sendTyped();
        });
        this.queue.addEventListener('click',
            () => this.submit(text => this.actions.queueMessage(text)));
        this.input.addEventListener('keydown', event => {
            if (this.completion.handleKey(event)) return;
            if (!enterSends(event, matchMedia('(pointer: coarse)').matches)) return;
            event.preventDefault();
            this.sendTyped();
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
        this.queue.hidden = !canQueue(context);
        this.tray.setAvailable(canAttach(context));
        this.referenceTray?.setAvailable(canAttach(context));
    }

    /** Puts the keyboard back where the explorer was opened from. */
    focusReferences(): void {
        (this.referenceTray && !this.referenceTray.button.hidden ? this.referenceTray.button : this.input).focus();
    }

    showError(message: string): void {
        this.error.textContent = message;
        this.error.hidden = false;
    }

    private fail(message: string, cause: unknown): void {
        console.error('[AgentBridge] ' + message, cause);
        // The IDE's own words, when it refused the request for a reason it gave.
        if (cause instanceof HttpError && cause.reason) this.showError(cause.reason);
        else this.showError(message + ' Check the connection and try again.');
    }

    /** Sends the text, with the attachments and referenced files when it is a new prompt. */
    private sendTyped(): void {
        const attaching = canAttach(this.context);
        const ids = attaching ? this.tray.ids() : [];
        if (ids === null) {
            this.showError(this.tray.problem() ?? 'The attachments are not ready.');
            return;
        }
        const files = attaching && this.files ? this.files.references.list() : [];
        this.submit(text => this.actions.sendMessage(text, this.context, ids, files)
            .then(() => {
                if (!attaching) return;
                this.tray.clear();
                this.files?.references.clear();
            })
            .catch((cause: unknown) => {
                if (cause instanceof HttpError && cause.status === GONE) this.tray.clear();
                throw cause;
            }));
    }

    private submit(deliver: (text: string) => Promise<void>): void {
        const text = this.input.value.trim();
        if (!text || this.busy) return;
        this.busy = true;
        this.send.disabled = true;
        this.queue.disabled = true;
        this.error.hidden = true;
        deliver(text)
            // Cleared only once accepted, so a failed send does not lose what was typed.
            .then(() => {
                this.input.value = '';
                this.completion.reset();
            })
            .catch((cause: unknown) => this.fail('Could not send the message.', cause))
            .finally(() => {
                this.busy = false;
                this.send.disabled = false;
                this.queue.disabled = false;
            });
    }
}
