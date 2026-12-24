/**
 * The compact chips the transcript shows for tool calls, sub-agents and thinking, like the IDE's
 * chat: a status mark and a short label, side by side in a row. Opening one shows its details
 * under the row.
 */
import {el} from '../dom';
import type {ChatEntry} from './model';
import {type ChipKind, chipKind, chipLabel, statusLabel, type StatusMark, statusMark} from './toolChip';

const SVG_NS = 'http://www.w3.org/2000/svg';

/** On a 16px grid, as the IDE draws them. Static markup, never user input. */
const MARKS: Record<StatusMark, string> = {
    spinner: '<circle cx="8" cy="8" r="5" fill="none" stroke="currentColor" stroke-width="1.75"'
        + ' stroke-dasharray="22 10" stroke-linecap="round"/>',
    filled: '<circle cx="8" cy="8" r="5" fill="currentColor"/>',
    outline: '<circle cx="8" cy="8" r="4.25" fill="none" stroke="currentColor" stroke-width="1.5"/>',
    // A quarter is missing at the bottom right, as in the IDE's 270° arcs.
    'filled-broken': '<path d="M8 8H13A5 5 0 1 0 8 13Z" fill="currentColor"/>',
    'outline-broken': '<path d="M12.25 8A4.25 4.25 0 1 0 8 12.25" fill="none" stroke="currentColor"'
        + ' stroke-width="1.5" stroke-linecap="round"/>',
};

function markIcon(mark: StatusMark): SVGSVGElement {
    const svg = document.createElementNS(SVG_NS, 'svg');
    svg.setAttribute('viewBox', '0 0 16 16');
    svg.setAttribute('width', '16');
    svg.setAttribute('height', '16');
    svg.setAttribute('aria-hidden', 'true');
    svg.setAttribute('focusable', 'false');
    svg.classList.add('tool-chip-mark');
    svg.dataset.mark = mark;
    svg.innerHTML = MARKS[mark];
    return svg;
}

interface ChipParts {
    readonly type: string;
    readonly kind: ChipKind;
    readonly mark: StatusMark | null;
    readonly label: string;
    /** Read out after the label and shown in the tooltip. */
    readonly status: string | null;
    readonly tooltip: string;
}

function chip(parts: ChipParts, ...body: Array<Node | string | null | false | undefined>): HTMLDetailsElement {
    const tooltip = parts.status ? `${parts.tooltip} (${parts.status})` : parts.tooltip;
    return el('details', {class: 'tool-chip', 'data-type': parts.type, 'data-kind': parts.kind},
        el('summary', {class: 'tool-chip-summary', title: tooltip},
            parts.mark && markIcon(parts.mark),
            el('span', {class: 'tool-chip-label'}, chipLabel(parts.label)),
            parts.status && el('span', {class: 'visually-hidden'}, ', ' + parts.status)),
        el('div', {class: 'tool-chip-body'}, ...body));
}

export function detail(label: string, text: string | null | undefined, truncated: boolean | undefined): HTMLElement | null {
    if (!text) return null;
    return el('div', {class: 'detail'},
        el('p', {class: 'detail-label'}, label),
        // Focusable so that keyboard users can scroll long output.
        el('pre', {class: 'detail-text', tabindex: '0', 'aria-label': label}, text),
        truncated && el('p', {class: 'detail-note'}, 'Shortened. The full text is in the IDE.'));
}

/** A tool call; the mark is filled when this plugin ran the tool, outlined when the agent did. */
export function toolChip(entry: ChatEntry): HTMLDetailsElement {
    const status = entry.denied ? 'denied' : entry.status;
    const title = entry.title ?? '';
    return chip({
            type: 'tool',
            kind: chipKind(entry.kind),
            mark: statusMark(status, Boolean(entry.tool)),
            label: title,
            status: statusLabel(status),
            tooltip: entry.description ? `${title}: ${entry.description}` : title,
        },
        el('p', {class: 'tool-chip-heading'}, title),
        entry.description && el('p', {class: 'detail-note'}, entry.description),
        entry.denialReason && el('p', {class: 'detail-note'}, entry.denialReason),
        detail('Input', entry.arguments, entry.argumentsTruncated),
        detail('Output', entry.result, entry.resultTruncated),
        !entry.arguments && !entry.result && !entry.denialReason
        && el('p', {class: 'detail-note'}, 'No input or output to show.'));
}

/** A sub-agent: the agent's own tool, so outlined. */
export function subAgentChip(entry: ChatEntry, ...body: Array<Node | string | null | false | undefined>): HTMLDetailsElement {
    const label = 'Sub-agent: ' + (entry.description || entry.agentType || 'agent');
    return chip({
        type: 'subagent',
        kind: 'other',
        mark: statusMark(entry.status, false),
        label,
        status: statusLabel(entry.status),
        tooltip: label,
    }, ...body);
}

export function thinkingChip(text: string): HTMLDetailsElement {
    return chip({type: 'thinking', kind: 'other', mark: null, label: 'Thinking', status: null, tooltip: 'Thinking'},
        el('p', {class: 'msg-text'}, text));
}
