import {SessionPanel} from '../activity/SessionPanel';
import {ToolCallList} from '../activity/ToolCallList';
import type {ChatEntry} from '../chat/model';
import {renderEntry} from '../chat/renderEntry';
import {appContext} from '../context';
import {el} from '../dom';

/** The sub-agents of the conversation, newest first. */
export function subAgents(entries: readonly ChatEntry[]): ChatEntry[] {
    return entries.filter(entry => entry.type === 'subagent').reverse();
}

/**
 * What the agent is doing: its recent tool calls (live), the sub-agents it started, and its plan,
 * tasks and session files. The session is read again when the view opens, after every turn, and
 * on Refresh, because nothing announces changes to it.
 */
export class ActivityView extends HTMLElement {
    private tools: ToolCallList | null = null;
    private session: SessionPanel | null = null;
    private readonly agentsSummary = el('p', {class: 'view-lead'});
    private readonly agentsList = el('div', {class: 'activity-list'});
    private readonly agentRows = new Map<string, { entry: ChatEntry; element: HTMLElement }>();
    /** Hidden until the tool calls and the conversation are in, so nothing below them jumps. */
    private readonly content = el('div', {hidden: ''});
    private toolsLoaded = false;
    private chatLoaded = false;
    private readonly cleanups: Array<() => void> = [];
    private wasRunning = false;

    connectedCallback(): void {
        const {activity, chat, store} = appContext();
        if (!this.tools || !this.session) {
            this.tools = new ToolCallList(id => activity.toolCall(id));
            this.session = new SessionPanel(() => activity.loadSession());
            this.content.append(
                this.tools.element,
                el('section', {class: 'activity-section', 'aria-labelledby': 'agents-title'},
                    el('h2', {id: 'agents-title'}, 'Sub-agents'), this.agentsSummary, this.agentsList),
                this.session.element);
            this.append(el('section', {class: 'view activity'},
                el('h1', {}, 'Activity'),
                el('p', {class: 'view-lead'}, 'What the agent is doing: its calls to the IDE’s tools, '
                    + 'the sub-agents it started, and its plan.'),
                this.content));
        }
        const tools = this.tools;
        const session = this.session;
        this.cleanups.push(
            activity.subscribeToolCalls((calls, loaded) => {
                tools.update(calls, loaded);
                this.toolsLoaded = loaded;
                this.revealWhenLoaded();
            }),
            activity.subscribeSession((content, loadedAt) => session.update(content, loadedAt)),
            chat.subscribe((value, loaded) => {
                this.showSubAgents(subAgents(value.entries));
                this.chatLoaded = loaded;
                this.revealWhenLoaded();
            }),
            store.subscribe(snapshot => {
                const running = snapshot.state?.running === true;
                // A turn just ended: the agent may have changed its plan.
                if (this.wasRunning && !running) void session.reload();
                this.wasRunning = running;
            }),
        );
        void session.reload();
    }

    disconnectedCallback(): void {
        for (const cleanup of this.cleanups.splice(0)) cleanup();
    }

    private revealWhenLoaded(): void {
        if (this.toolsLoaded && this.chatLoaded) this.content.hidden = false;
    }

    private showSubAgents(agents: readonly ChatEntry[]): void {
        this.agentsSummary.textContent = agents.length === 0
            ? 'The agent has not started a sub-agent in this conversation.'
            : `${agents.length === 1 ? '1 sub-agent' : agents.length + ' sub-agents'} in this conversation`;
        const ids = new Set(agents.map(entry => entry.id));
        for (const id of this.agentRows.keys()) if (!ids.has(id)) this.agentRows.delete(id);
        const elements: HTMLElement[] = [];
        for (const entry of agents) {
            let row = this.agentRows.get(entry.id);
            // An entry that did not change keeps its element, and with it whether it is open.
            if (row?.entry !== entry) {
                const element = renderEntry(entry);
                if (!element) continue;
                row = {entry, element};
                this.agentRows.set(entry.id, row);
            }
            elements.push(row.element);
        }
        this.agentsList.replaceChildren(...elements);
    }
}
