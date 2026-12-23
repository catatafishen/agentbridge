import {el} from '../dom';

/** The existing web UI, still served at the root while the redesign is built view by view. */
const CLASSIC_UI_PATH = '/';

interface Placeholder {
    readonly title: string;
    readonly summary: string;
    /** What the existing UI offers for this today, if anything. */
    readonly classicHint: string;
}

/**
 * A destination whose content has not been built yet. It says so plainly and points at the
 * existing UI rather than showing an empty screen.
 */
function placeholderView(config: Placeholder): CustomElementConstructor {
    return class extends HTMLElement {
        connectedCallback(): void {
            if (this.firstChild) return;
            const classic = el('a', {href: CLASSIC_UI_PATH, target: '_self'}, 'Open the classic web UI');
            this.append(el('section', {class: 'view'},
                el('h1', {}, config.title),
                el('p', {class: 'view-lead'}, config.summary),
                el('div', {class: 'notice'},
                    el('p', {}, 'This view is not available in the new web UI yet. ' + config.classicHint),
                    el('p', {}, classic)),
            ));
        }
    };
}

export const ChatView = placeholderView({
    title: 'Chat',
    summary: 'Follow the conversation with the agent, send and steer prompts, and answer its '
        + 'permission requests and questions.',
    classicHint: 'Prompts can be sent from the classic web UI.',
});

export const ChangesView = placeholderView({
    title: 'Changes',
    summary: 'Review the files the agent has edited: read each diff, then approve it or revert it '
        + 'with a reason.',
    classicHint: 'The classic web UI lists the changed files in its Diff tab.',
});

export const ActivityView = placeholderView({
    title: 'Activity',
    summary: 'See what the agent is doing right now: its plan and todos, live tool calls, '
        + 'sub-agents and session files.',
    classicHint: 'The classic web UI shows these in its Plan and MCP tabs.',
});

export const HistoryView = placeholderView({
    title: 'History',
    summary: 'Find earlier sessions and prompts, and resume a session where it left off.',
    classicHint: 'The classic web UI lists this session’s prompts in its Prompts tab.',
});

export class NotFoundView extends HTMLElement {
    connectedCallback(): void {
        if (this.firstChild) return;
        this.append(el('section', {class: 'view'},
            el('h1', {}, 'Page not found'),
            el('p', {class: 'view-lead'}, 'There is nothing at this address. Use the navigation to pick a view.'),
        ));
    }
}
