import {describe, expect, it, vi} from 'vitest';
import {applyChatEvent, EMPTY_CHAT, NO_PENDING} from '../chat-ui/src/app/chat/model.ts';
import {ChatActions} from '../chat-ui/src/app/chat/actions.ts';
import {canQueue} from '../chat-ui/src/app/chat/Composer.ts';
import {actionButtonClass, PendingPanel} from '../chat-ui/src/app/chat/PendingPanel.ts';

const question = (extra = {}) => ({
    reqId: 'q1', question: 'Push now?', options: [{label: 'Yes', text: 'yes'}],
    actions: [{label: 'Force push', tool: 'git_push', style: 'danger'}],
    deadline: Date.UTC(2099, 0, 1), ...extra,
});

describe('pending state', () => {
    it('carries the question actions and the messages queued for after the turn', () => {
        const pending = {
            ...NO_PENDING,
            question: question(),
            queued: [{id: 'm1', text: 'then test', caption: 'Sends in 5s'}]
        };
        const chat = applyChatEvent(EMPTY_CHAT, 'chat.pending', pending);
        expect(chat.pending.question.actions[0].tool).toBe('git_push');
        expect(chat.pending.queued[0].caption).toBe('Sends in 5s');
    });

    it('is refused without its queue or a question without its actions', () => {
        const {queued: _queued, ...withoutQueue} = NO_PENDING;
        expect(() => applyChatEvent(EMPTY_CHAT, 'chat.pending', withoutQueue)).toThrow(/Malformed pending/);
        const {actions: _actions, ...withoutActions} = question();
        expect(() => applyChatEvent(EMPTY_CHAT, 'chat.pending', {...NO_PENDING, question: withoutActions}))
            .toThrow(/Malformed question/);
    });
});

describe('canQueue', () => {
    it('offers Queue only while a turn runs and no question waits', () => {
        expect(canQueue({running: true, questionOpen: false})).toBe(true);
        expect(canQueue({running: false, questionOpen: false})).toBe(false);
        expect(canQueue({running: true, questionOpen: true})).toBe(false);
    });
});

describe('actionButtonClass', () => {
    it('makes danger and primary actions stand out and keeps the rest quiet', () => {
        expect(actionButtonClass('danger')).toBe('button button-danger');
        expect(actionButtonClass('primary')).toBe('button');
        expect(actionButtonClass('success')).toBe('button');
        expect(actionButtonClass('warning')).toBe('button button-quiet');
        expect(actionButtonClass('default')).toBe('button button-quiet');
    });
});

describe('ChatActions', () => {
    it('posts a queued message, taking one back, and an action press to their endpoints', async () => {
        const post = vi.fn(async () => undefined);
        const actions = new ChatActions(post);
        await actions.queueMessage('then test');
        await actions.cancelQueued('m1');
        await actions.runQuestionAction('q1', 2);
        expect(post.mock.calls).toEqual([
            ['/queue', {text: 'then test'}],
            ['/cancel-queued', {id: 'm1'}],
            ['/question-action', {reqId: 'q1', index: 2}],
        ]);
    });
});

describe('PendingPanel', () => {
    const panelWith = (pending, actions = {}) => {
        const onError = vi.fn();
        const panel = new PendingPanel(actions, onError);
        panel.update({...NO_PENDING, ...pending});
        return {panel, onError};
    };

    it('presses an action by its position and says which tool it runs', async () => {
        const runQuestionAction = vi.fn(async () => undefined);
        const {panel} = panelWith({
            question: question({
                actions: [
                    {label: 'Run tests', tool: 'run_tests', style: 'primary'},
                    {label: 'Force push', tool: 'git_push', style: 'danger'},
                ],
            }),
        }, {runQuestionAction});
        const push = [...panel.element.querySelectorAll('button')].find(b => b.textContent === 'Force push');
        expect(push.title).toBe('Runs git_push in the IDE');
        expect(push.className).toBe('button button-danger');
        push.click();
        expect(runQuestionAction).toHaveBeenCalledWith('q1', 1);
        expect(push.disabled).toBe(true);
    });

    it('shows a queued message with its caption, or says when it is sent, and takes it back', () => {
        const cancelQueued = vi.fn(async () => undefined);
        const {panel} = panelWith({
            queued: [{id: 'm1', text: 'then test'}, {id: 'm2', text: 'later', caption: 'Sends in 5s'}],
        }, {cancelQueued});
        const labels = [...panel.element.querySelectorAll('.detail-label')].map(p => p.textContent);
        expect(labels).toEqual(['Sent when this turn ends', 'Sends in 5s']);
        panel.element.querySelector('button').click();
        expect(cancelQueued).toHaveBeenCalledWith('m1');
    });

    it('enables the buttons again and reports when taking a message back fails', async () => {
        const cancelQueued = vi.fn(async () => {
            throw new Error('offline');
        });
        const {panel, onError} = panelWith({queued: [{id: 'm1', text: 'x'}]}, {cancelQueued});
        const button = panel.element.querySelector('button');
        vi.spyOn(console, 'error').mockImplementation(() => undefined);
        button.click();
        await vi.waitFor(() => expect(onError).toHaveBeenCalled());
        expect(button.disabled).toBe(false);
    });
});
