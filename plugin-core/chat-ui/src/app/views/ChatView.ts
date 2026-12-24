import {ChatActions} from '../chat/actions';
import {Composer} from '../chat/Composer';
import {ConnectCard} from '../chat/ConnectCard';
import {ContextGauge} from '../chat/ContextGauge';
import type {ChatState} from '../chat/model';
import {EMPTY_CHAT} from '../chat/model';
import {PendingPanel} from '../chat/PendingPanel';
import {Transcript} from '../chat/Transcript';
import {appContext} from '../context';
import {el} from '../dom';
import type {AppState, Choice} from '../store';

/**
 * The conversation with the agent: the transcript, whatever waits for the user, and the message
 * box (or, while no agent is connected, the card that connects one).
 */
export class ChatView extends HTMLElement {
    private readonly actions = new ChatActions();
    private readonly transcript = new Transcript();
    private readonly composer = new Composer(this.actions);
    private readonly connectCard = new ConnectCard(this.actions);
    private readonly pending = new PendingPanel(this.actions, message => this.composer.showError(message));
    private readonly modelSelect = el('select', {id: 'chat-model', class: 'text-input'});
    private readonly modelPicker = el('div', {class: 'model-picker'},
        el('label', {for: 'chat-model'}, 'Model'), this.modelSelect);
    private readonly gauge = new ContextGauge();
    private readonly toolbar = el('div', {class: 'chat-toolbar'}, this.modelPicker, this.gauge.element);
    private readonly cleanups: Array<() => void> = [];
    private models: readonly Choice[] = [];
    private chat: ChatState = EMPTY_CHAT;
    private loaded = false;
    private state: AppState | null = null;

    connectedCallback(): void {
        if (!this.firstChild) {
            this.modelSelect.addEventListener('change', () => {
                this.actions.selectModel(this.modelSelect.value).catch((cause: unknown) => {
                    console.error('[AgentBridge] model change failed', cause);
                    this.composer.showError('Could not change the model. Check the connection and try again.');
                });
            });
            this.append(el('section', {class: 'chat'},
                el('h1', {class: 'visually-hidden'}, 'Chat'),
                this.toolbar, this.transcript.element, this.pending.element,
                this.composer.element, this.connectCard.element));
        }
        const {store, chat} = appContext();
        this.cleanups.push(
            store.subscribe(snapshot => {
                this.state = snapshot.state;
                this.render();
            }),
            chat.subscribe((value, loaded) => {
                this.chat = value;
                this.loaded = loaded;
                this.render();
            }),
        );
    }

    disconnectedCallback(): void {
        for (const cleanup of this.cleanups.splice(0)) cleanup();
    }

    private render(): void {
        const state = this.state;
        const connected = state?.connected === true;
        const running = state?.running === true;

        this.transcript.update(this.chat, this.loaded, running);
        this.pending.update(this.chat.pending);
        this.composer.update({running, questionOpen: this.chat.pending.question !== null});
        this.composer.element.hidden = !connected;
        // Until the first state arrives it is not known whether an agent is connected.
        this.connectCard.element.hidden = connected || !state;
        if (state) this.connectCard.update(state.profiles);
        if (connected) this.connectCard.reset();
        this.showModels(state, connected);
    }

    private showModels(state: AppState | null, connected: boolean): void {
        const hasModels = state !== null && state.models.length > 0;
        const context = connected ? state?.context ?? null : null;
        this.modelPicker.hidden = !hasModels;
        this.gauge.update(context);
        this.toolbar.hidden = !connected || (!hasModels && context === null);
        if (!state) return;
        if (state.models !== this.models) {
            this.models = state.models;
            this.modelSelect.replaceChildren(...state.models.map(model => el('option', {value: model.id}, model.name)));
        }
        // Not while the list is open: the choice the user is making must not be replaced under them.
        if (document.activeElement !== this.modelSelect) this.modelSelect.value = state.model;
    }
}
