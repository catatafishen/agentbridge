import {formatDuration, formatTime} from '../chat/renderEntry';
import {el} from '../dom';
import type {ToolCall, ToolCallDetail} from './model';

const STATUS_LABELS = {running: 'Running', complete: 'Done', failed: 'Failed'} as const;

/** "3 recent calls, 1 running". */
export function toolCallSummary(calls: readonly ToolCall[]): string {
    if (calls.length === 0) return 'No tool calls yet. Calls the agent makes to the IDE show up here as they happen.';
    const running = calls.filter(call => call.status === 'running').length;
    const recent = calls.length === 1 ? '1 recent call' : `${calls.length} recent calls`;
    return running > 0 ? `${recent}, ${running} running` : recent;
}

function block(label: string, text: string): HTMLElement | null {
    if (!text) return null;
    return el('div', {class: 'detail'},
        el('p', {class: 'detail-label'}, label),
        // Focusable so that keyboard users can scroll long text.
        el('pre', {class: 'detail-text', tabindex: '0', 'aria-label': label}, text));
}

/** The body of an opened call: its input, output and the hooks that ran around it. */
export function renderToolCallDetail(detail: ToolCallDetail): HTMLElement[] {
    const parts: Array<HTMLElement | null> = [
        block('Input', detail.input),
        detail.originalInput === null ? null : block('Input before a hook changed it', detail.originalInput),
        block('Output', detail.output),
    ];
    if (detail.hookStages.length > 0) {
        parts.push(el('div', {class: 'detail'},
            el('p', {class: 'detail-label'}, 'Hooks'),
            el('ul', {class: 'hook-list'}, ...detail.hookStages.map(stage => el('li', {},
                `${stage.trigger}: ${stage.script}, ${stage.outcome} (${stage.durationMs} ms)`,
                stage.detail && el('span', {class: 'detail-note'}, ' ' + stage.detail))))));
    }
    if (!detail.input && !detail.output) parts.push(el('p', {class: 'detail-note'}, 'No input or output to show.'));
    return parts.filter(part => part !== null);
}

interface Row {
    call: ToolCall;
    readonly item: HTMLLIElement;
    readonly details: HTMLDetailsElement;
    readonly summary: HTMLElement;
    readonly body: HTMLElement;
    /** The status whose details are shown, so a call that finishes is fetched again. */
    shown: string | null;
}

/**
 * The agent's recent MCP tool calls, newest first. A call shows its input and output when opened;
 * those are fetched then, not sent with the list.
 */
export class ToolCallList {
    private readonly summary = el('p', {class: 'view-lead'}, 'Loading tool calls…');
    private readonly list = el('ul', {class: 'activity-list'});
    readonly element = el('section', {class: 'activity-section', 'aria-labelledby': 'tools-title'},
        el('h2', {id: 'tools-title'}, 'Tool calls'), this.summary, this.list);
    private readonly rows = new Map<number, Row>();

    constructor(private readonly loadDetail: (id: number) => Promise<ToolCallDetail | null>) {
    }

    update(calls: readonly ToolCall[], loaded: boolean): void {
        this.summary.textContent = loaded ? toolCallSummary(calls) : 'Loading tool calls…';
        const ids = new Set(calls.map(call => call.id));
        for (const id of this.rows.keys()) if (!ids.has(id)) this.rows.delete(id);
        const items: HTMLLIElement[] = [];
        for (const call of [...calls].reverse()) {
            let row = this.rows.get(call.id);
            if (!row) {
                row = this.createRow(call);
                this.rows.set(call.id, row);
            } else if (row.call !== call) {
                row.call = call;
                this.fillSummary(row);
                if (row.details.open) void this.showDetail(row);
            }
            items.push(row.item);
        }
        // The same elements are put back, so an opened call stays open.
        this.list.replaceChildren(...items);
    }

    private createRow(call: ToolCall): Row {
        const summary = el('summary', {class: 'chip-summary'});
        const body = el('div', {class: 'chip-body'});
        const details = el('details', {class: 'chip', 'data-kind': 'tool'}, summary, body);
        const row: Row = {call, item: el('li', {}, details), details, summary, body, shown: null};
        this.fillSummary(row);
        details.addEventListener('toggle', () => {
            if (details.open) void this.showDetail(row);
        });
        return row;
    }

    private fillSummary(row: Row): void {
        const {call} = row;
        const facts = [call.tool, formatTime(new Date(call.started).toISOString())];
        if (call.durationMs !== null) facts.push(formatDuration(call.durationMs));
        row.summary.replaceChildren(
            el('span', {class: 'chip-title'}, call.title),
            el('span', {class: 'chip-description'}, facts.filter(Boolean).join(' · ')),
            el('span', {class: 'badge', 'data-status': call.status}, STATUS_LABELS[call.status]));
    }

    private async showDetail(row: Row): Promise<void> {
        const status = row.call.status;
        if (row.shown === status) return;
        row.shown = status;
        if (!row.body.firstChild) row.body.replaceChildren(el('p', {class: 'detail-note'}, 'Loading…'));
        try {
            const detail = await this.loadDetail(row.call.id);
            if (row.shown !== status) return;
            row.body.replaceChildren(...(detail
                ? renderToolCallDetail(detail)
                : [el('p', {class: 'detail-note'}, 'This call is no longer kept. Only the most recent ones are.')]));
        } catch (cause) {
            console.error('[AgentBridge] could not load a tool call', cause);
            row.shown = null;
            row.body.replaceChildren(el('p', {class: 'form-error'},
                'Could not load this call. Close it and open it again to retry.'));
        }
    }
}
