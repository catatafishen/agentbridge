import {formatTime, markdown} from '../chat/renderEntry';
import {el} from '../dom';
import {formatSize, planProgress, type SessionContent, type Todo, todoLabel} from './model';

/** What the agent keeps in its session directory: its plan, its task list and its files. */
export class SessionPanel {
    private readonly refresh = el('button', {type: 'button', class: 'button button-quiet'}, 'Refresh');
    private readonly updated = el('p', {class: 'detail-note'});
    private readonly error = el('p', {class: 'form-error', role: 'alert'});
    private readonly plan = el('div', {class: 'plan'});
    private readonly todos = el('div', {});
    private readonly files = el('div', {});
    /** Hidden until the first read, which would otherwise push the file list down as it lands. */
    readonly element = el('div', {class: 'activity-session', hidden: ''},
        el('section', {class: 'activity-section', 'aria-labelledby': 'plan-title'},
            el('div', {class: 'section-head'}, el('h2', {id: 'plan-title'}, 'Plan'), this.refresh),
            this.updated, this.error, this.plan, this.todos),
        el('section', {class: 'activity-section', 'aria-labelledby': 'files-title'},
            el('h2', {id: 'files-title'}, 'Session files'), this.files));
    private shown: SessionContent | null = null;

    /** `onRefresh` reads the session again; its failure is reported here. */
    constructor(private readonly onRefresh: () => Promise<void>) {
        this.refresh.addEventListener('click', () => void this.reload());
    }

    async reload(): Promise<void> {
        this.refresh.disabled = true;
        this.error.textContent = '';
        try {
            await this.onRefresh();
        } catch (cause) {
            console.error('[AgentBridge] could not read the agent session', cause);
            this.element.hidden = false;
            this.error.textContent = 'Could not read the agent’s session. Check the connection and try again.';
        } finally {
            this.refresh.disabled = false;
        }
    }

    update(session: SessionContent, loadedAt: Date | null): void {
        this.updated.textContent = loadedAt ? 'Updated ' + formatTime(loadedAt.toISOString()) : 'Loading…';
        if (loadedAt) this.element.hidden = false;
        // Drawn again only when it changed: a re-read that finds the same content keeps the scroll.
        if (session === this.shown) return;
        this.shown = session;
        if (!session.available) {
            this.plan.replaceChildren(el('p', {class: 'notice'},
                'No agent session is running. Its plan and files show up here once the agent starts.'));
            this.todos.replaceChildren();
            this.files.replaceChildren(el('p', {class: 'detail-note'}, 'No session files.'));
            return;
        }
        this.showPlan(session);
        this.showTodos(session.todos);
        this.showFiles(session);
    }

    private showPlan(session: SessionContent): void {
        const plan = session.plan;
        if (!plan) {
            this.plan.replaceChildren(el('p', {class: 'detail-note'},
                'The agent has not written a plan in this session. Ask it to make one for a longer task.'));
            return;
        }
        const progress = planProgress(plan);
        const parts: Node[] = [];
        if (progress) {
            parts.push(el('div', {class: 'plan-progress'},
                el('progress', {max: String(plan.total), value: String(plan.done), 'aria-label': 'Plan progress'}),
                el('span', {}, progress)));
        }
        parts.push(markdown(plan.markdown, 'markdown plan-text'));
        if (plan.truncated) {
            parts.push(el('p', {class: 'detail-note'}, 'The plan is longer than shown. The rest is in the IDE.'));
        }
        this.plan.replaceChildren(...parts);
    }

    private showTodos(todos: readonly Todo[]): void {
        if (todos.length === 0) {
            this.todos.replaceChildren();
            return;
        }
        this.todos.replaceChildren(
            el('h3', {}, 'Tasks'),
            el('ul', {class: 'todo-list'}, ...todos.map(todo => el('li', {class: 'todo'},
                el('span', {class: 'badge', 'data-status': todo.status}, todoLabel(todo.status)),
                el('span', {class: 'todo-text'},
                    el('span', {class: 'todo-title'}, todo.title),
                    todo.description && el('span', {class: 'detail-note'}, todo.description))))));
    }

    private showFiles(session: SessionContent): void {
        if (session.files.length === 0) {
            this.files.replaceChildren(el('p', {class: 'detail-note'}, 'The session directory is empty.'));
            return;
        }
        this.files.replaceChildren(
            el('ul', {class: 'file-list'}, ...session.files.map(file => el('li', {},
                el('span', {class: 'file-path'}, file.path),
                el('span', {class: 'detail-note'}, formatSize(file.size))))),
            el('p', {class: 'detail-note'}, (session.filesTruncated ? 'Only the first files are listed. ' : '')
                + 'Open them from the Plan tab in the IDE.'));
    }
}
