import {el} from '../dom';
import type {ChatActions, PermissionChoice} from './actions';
import type {Pending, PermissionRequest, Question, QuestionAction, QueuedMessage, QueuedNudge} from './model';
import {formatTime, markdown} from './renderEntry';

const PERMISSION_CHOICES: ReadonlyArray<{ value: PermissionChoice; label: string; primary?: boolean }> = [
    {value: 'deny', label: 'Deny'},
    {value: 'once', label: 'Allow once', primary: true},
    {value: 'session', label: 'Allow for this session'},
    {value: 'always', label: 'Always allow'},
];

/** The button class for an action's style; danger and primary stand out, the rest stay quiet. */
export function actionButtonClass(style: string): string {
    if (style === 'danger') return 'button button-danger';
    if (style === 'primary' || style === 'success') return 'button';
    return 'button button-quiet';
}

/**
 * What waits for the user, above the composer: permission requests, the agent's question,
 * messages that have not reached the agent yet, and messages queued for after the turn.
 */
export class PendingPanel {
    /** Announced when its content changes, since the agent is blocked until the user acts. */
    readonly element = el('div', {class: 'chat-pending', 'aria-live': 'polite'});
    private shown: Pending | null = null;

    /** `onError` is told what failed, in words for the user. */
    constructor(private readonly actions: ChatActions, private readonly onError: (message: string) => void) {
    }

    update(pending: Pending): void {
        // Drawn again only when it changed, or a button would lose focus while text streams in.
        if (pending === this.shown) return;
        this.shown = pending;
        this.element.replaceChildren(
            ...pending.permissions.map(request => this.permission(request)),
            ...(pending.question ? [this.question(pending.question)] : []),
            ...pending.nudges.map(nudge => this.nudge(nudge)),
            ...pending.queued.map(message => this.queued(message)),
        );
    }

    /** Runs an action from a card; its buttons stay disabled unless it fails. */
    private run(card: HTMLElement, action: () => Promise<void>, failure: string): void {
        const buttons = [...card.querySelectorAll('button')];
        for (const button of buttons) button.disabled = true;
        action().catch((cause: unknown) => {
            console.error('[AgentBridge] ' + failure, cause);
            this.onError(failure);
            for (const button of buttons) button.disabled = false;
        });
    }

    private permission(request: PermissionRequest): HTMLElement {
        const titleId = 'permission-' + request.reqId;
        const buttons = el('div', {class: 'card-actions'});
        const card = el('section', {class: 'card pending-card', 'aria-labelledby': titleId},
            el('h2', {id: titleId}, 'Allow ' + request.tool + '?'),
            request.description && el('pre', {class: 'detail-text', tabindex: '0', 'aria-label': 'Request details'},
                request.description),
            buttons);
        for (const choice of PERMISSION_CHOICES) {
            const button = el('button',
                {type: 'button', class: choice.primary ? 'button' : 'button button-quiet'}, choice.label);
            button.addEventListener('click', () => this.run(card,
                () => this.actions.answerPermission(request.reqId, choice.value),
                'Could not send your decision. Check the connection and try again.'));
            buttons.append(button);
        }
        return card;
    }

    private question(question: Question): HTMLElement {
        const titleId = 'question-' + question.reqId;
        const buttons = el('div', {class: 'card-actions'});
        const until = formatTime(new Date(question.deadline).toISOString());
        const card = el('section', {class: 'card pending-card', 'aria-labelledby': titleId},
            el('h2', {id: titleId}, 'The agent has a question'),
            markdown(question.question, 'markdown'),
            buttons,
            el('p', {class: 'detail-note'},
                `Pick an answer or write your own below. The agent waits until ${until}.`));
        for (const option of question.options) {
            const button = el('button', {type: 'button', class: 'button button-quiet'}, option.label);
            // An open question takes typed text as its answer, so an option is sent the same way.
            button.addEventListener('click', () => this.run(card,
                () => this.actions.sendMessage(option.text, {running: true, questionOpen: true}),
                'Could not send your answer. Check the connection and try again.'));
            buttons.append(button);
        }
        question.actions.forEach((action, index) =>
            buttons.append(this.questionAction(card, question.reqId, action, index)));
        return card;
    }

    /** A button that runs an IDE tool; its result becomes the answer, as in the IDE. */
    private questionAction(card: HTMLElement, reqId: string, action: QuestionAction, index: number): HTMLElement {
        const button = el('button', {
            type: 'button', class: actionButtonClass(action.style),
            title: `Runs ${action.tool} in the IDE`,
        }, action.label);
        button.addEventListener('click', () => this.run(card,
            () => this.actions.runQuestionAction(reqId, index),
            `Could not run ${action.label}. Check the connection and try again.`));
        return button;
    }

    private queued(message: QueuedMessage): HTMLElement {
        const takeBack = el('button', {type: 'button', class: 'button button-quiet'}, 'Take back');
        const card = el('section', {
                class: 'card pending-card pending-nudge',
                'aria-label': 'Message queued for after this turn'
            },
            el('div', {},
                el('p', {class: 'detail-label'}, message.caption ?? 'Sent when this turn ends'),
                el('p', {class: 'msg-text'}, message.text)),
            takeBack);
        takeBack.addEventListener('click', () => this.run(card,
            () => this.actions.cancelQueued(message.id),
            'Could not take the message back. Check the connection and try again.'));
        return card;
    }

    private nudge(nudge: QueuedNudge): HTMLElement {
        const cancel = el('button', {type: 'button', class: 'button button-quiet'}, 'Cancel');
        const card = el('section', {
                class: 'card pending-card pending-nudge',
                'aria-label': 'Message waiting to be read'
            },
            el('div', {},
                el('p', {class: 'detail-label'}, 'The agent reads this at its next step'),
                el('p', {class: 'msg-text'}, nudge.text)),
            cancel);
        cancel.addEventListener('click', () => this.run(card,
            () => this.actions.cancelNudge(nudge.id),
            'Could not cancel the message. Check the connection and try again.'));
        return card;
    }
}
