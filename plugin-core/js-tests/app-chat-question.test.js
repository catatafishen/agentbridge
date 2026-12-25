import {describe, expect, it} from 'vitest';
import {askedQuestion} from '../chat-ui/src/app/chat/question.ts';
import {renderEntry} from '../chat-ui/src/app/chat/renderEntry.ts';

const call = (overrides = {}) => ({
    id: 'q1', type: 'tool', ts: '2026-01-05T09:00:10Z', title: 'prompt_user', kind: 'other', status: 'complete',
    tool: 'prompt_user', arguments: JSON.stringify({question: 'UTC or **local** time?'}), result: 'Local time',
    ...overrides,
});

describe('askedQuestion', () => {
    it('reads the question from the input and the answer from the output', () => {
        expect(askedQuestion(call())).toEqual({question: 'UTC or **local** time?', answer: 'Local time', problem: null});
    });

    it('says why no answer came when the tool reports an error', () => {
        expect(askedQuestion(call({result: 'Error: user response timed out'})))
            .toEqual({question: 'UTC or **local** time?', answer: null, problem: 'user response timed out'});
    });

    it('leaves a call that is still waiting to the pending card', () => {
        expect(askedQuestion(call({status: 'running', result: null}))).toBeNull();
        expect(askedQuestion(call({status: 'pending'}))).toBeNull();
        expect(askedQuestion(call({result: null}))).toBeNull();
    });

    it('leaves buttons that answer later, unreadable input and other tools as chips', () => {
        expect(askedQuestion(call({arguments: JSON.stringify({question: 'Push?', wait: false})}))).toBeNull();
        expect(askedQuestion(call({argumentsTruncated: true}))).toBeNull();
        expect(askedQuestion(call({arguments: '{"question": "cut'}))).toBeNull();
        expect(askedQuestion(call({arguments: '["question"]'}))).toBeNull();
        expect(askedQuestion(call({arguments: JSON.stringify({question: '  '})}))).toBeNull();
        expect(askedQuestion(call({tool: 'read_file'}))).toBeNull();
        // Run by the agent itself under the same title: not the plugin's tool.
        expect(askedQuestion(call({tool: null}))).toBeNull();
    });
});

describe('rendering a question', () => {
    it('draws the question as the agent and the answer as the user, with no chip', () => {
        const node = renderEntry(call());
        const agent = node.querySelector('.msg-agent');
        const user = node.querySelector('.msg-user');
        expect(agent.querySelector('.msg-speaker').textContent).toBe('Agent asked');
        // Rendered as Markdown: the asterisks become formatting.
        expect(agent.querySelector('.markdown').textContent.trim()).toBe('UTC or local time?');
        expect(user.querySelector('.msg-speaker').textContent).toBe('You answered');
        expect(user.querySelector('.msg-text').textContent).toBe('Local time');
        expect(node.querySelector('.tool-chip')).toBeNull();
    });

    it('notes a missing answer in place of the user bubble', () => {
        const node = renderEntry(call({result: 'Error: user cancelled'}));
        expect(node.querySelector('.msg-user')).toBeNull();
        expect(node.querySelector('.chat-note').textContent).toBe('No answer: user cancelled');
    });

    it('keeps the answer as text, not Markdown', () => {
        const node = renderEntry(call({result: '<b>yes</b>'}));
        expect(node.querySelector('.msg-user b')).toBeNull();
        expect(node.querySelector('.msg-user .msg-text').textContent).toBe('<b>yes</b>');
    });

    it('draws a waiting call as a tool chip', () => {
        expect(renderEntry(call({status: 'running', result: null})).classList.contains('tool-chip')).toBe(true);
    });
});
