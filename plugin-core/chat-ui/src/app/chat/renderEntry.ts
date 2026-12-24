/**
 * Draws one transcript entry. Server text reaches the page as text nodes, except Markdown, which
 * goes through the renderer that escapes everything it does not produce itself.
 */
import {renderMarkdown} from '../../renderMarkdown';
import {el} from '../dom';
import type {ChatEntry} from './model';

const STATUS_LABELS: Record<string, string> = {
    pending: 'Waiting',
    running: 'Running',
    complete: 'Done',
    failed: 'Failed',
    denied: 'Denied',
};

/** Markdown as elements. Links open in a new tab, and only web links stay links. */
export function markdown(text: string, className: string): HTMLElement {
    const container = el('div', {class: className});
    container.innerHTML = renderMarkdown(text);
    for (const link of container.querySelectorAll('a')) {
        const href = link.getAttribute('href') ?? '';
        if (/^https?:\/\//i.test(href)) {
            link.target = '_blank';
            link.rel = 'noopener noreferrer';
        } else {
            link.removeAttribute('href');
        }
    }
    return container;
}

export function formatDuration(ms: number): string {
    const seconds = Math.round(ms / 1000);
    if (seconds < 60) return seconds + 's';
    const minutes = Math.floor(seconds / 60);
    if (minutes < 60) return `${minutes}m ${seconds % 60}s`;
    return `${Math.floor(minutes / 60)}h ${minutes % 60}m`;
}

export function formatCount(n: number): string {
    if (n < 1000) return String(n);
    if (n < 1_000_000) return (n / 1000).toFixed(n < 10_000 ? 1 : 0) + 'k';
    return (n / 1_000_000).toFixed(1) + 'M';
}

/** The parts of a turn's summary line that have something to say. */
export function statsParts(entry: ChatEntry): string[] {
    const parts: string[] = [];
    if (entry.model) parts.push(entry.model);
    if (entry.durationMs) parts.push(formatDuration(entry.durationMs));
    if (entry.inputTokens || entry.outputTokens) {
        parts.push(`${formatCount(entry.inputTokens ?? 0)} in, ${formatCount(entry.outputTokens ?? 0)} out`);
    }
    if (entry.costUsd) parts.push('$' + entry.costUsd.toFixed(entry.costUsd < 0.1 ? 3 : 2));
    if (entry.toolCalls) parts.push(entry.toolCalls === 1 ? '1 tool call' : `${entry.toolCalls} tool calls`);
    if (entry.linesAdded || entry.linesRemoved) {
        parts.push(`+${entry.linesAdded ?? 0} −${entry.linesRemoved ?? 0} lines`);
    }
    return parts;
}

export function formatTime(ts: string): string {
    if (!ts) return '';
    const date = new Date(ts);
    if (Number.isNaN(date.getTime())) return '';
    return date.toLocaleTimeString([], {hour: '2-digit', minute: '2-digit'});
}

function detail(label: string, text: string | null | undefined, truncated: boolean | undefined): HTMLElement | null {
    if (!text) return null;
    return el('div', {class: 'detail'},
        el('p', {class: 'detail-label'}, label),
        // Focusable so that keyboard users can scroll long output.
        el('pre', {class: 'detail-text', tabindex: '0', 'aria-label': label}, text),
        truncated && el('p', {class: 'detail-note'}, 'Shortened. The full text is in the IDE.'));
}

function statusBadge(status: string | null | undefined): HTMLElement | null {
    if (!status) return null;
    // A status this client has no label for is shown as the server named it.
    return el('span', {class: 'badge', 'data-status': status}, STATUS_LABELS[status] ?? status);
}

function toolCall(entry: ChatEntry): HTMLElement {
    const status = entry.denied ? 'denied' : entry.status;
    return el('details', {class: 'chip', 'data-kind': 'tool'},
        el('summary', {class: 'chip-summary'},
            el('span', {class: 'chip-title'}, entry.title ?? ''),
            entry.description && el('span', {class: 'chip-description'}, entry.description),
            statusBadge(status)),
        el('div', {class: 'chip-body'},
            entry.denialReason && el('p', {class: 'detail-note'}, entry.denialReason),
            detail('Input', entry.arguments, entry.argumentsTruncated),
            detail('Output', entry.result, entry.resultTruncated),
            !entry.arguments && !entry.result && !entry.denialReason
            && el('p', {class: 'detail-note'}, 'No input or output to show.')));
}

function subAgent(entry: ChatEntry): HTMLElement {
    return el('details', {class: 'chip', 'data-kind': 'subagent'},
        el('summary', {class: 'chip-summary'},
            el('span', {class: 'chip-title'}, 'Sub-agent: ' + (entry.agentType || 'agent')),
            entry.description && el('span', {class: 'chip-description'}, entry.description),
            statusBadge(entry.status)),
        el('div', {class: 'chip-body'},
            detail('Task', entry.prompt, entry.promptTruncated),
            entry.result ? markdown(entry.result, 'markdown') : el('p', {class: 'detail-note'}, 'No result yet.'),
            entry.resultTruncated && el('p', {class: 'detail-note'}, 'Shortened. The full text is in the IDE.'),
            subAgentTranscript(entry)));
}

/**
 * What the sub-agent itself said and did, folded: it can be long, and its result above is what the
 * main agent got. Drawn only when opened. Absent while it runs: the IDE attaches it when it finishes.
 */
function subAgentTranscript(entry: ChatEntry): HTMLElement | null {
    const children = entry.children ?? [];
    if (children.length === 0) return null;
    const body = el('div', {class: 'subagent-transcript'});
    const section = el('details', {class: 'chip', 'data-kind': 'transcript'},
        el('summary', {class: 'chip-summary'},
            el('span', {class: 'chip-title'}, 'Its conversation'),
            el('span', {class: 'chip-description'}, children.length === 1 ? '1 step' : `${children.length} steps`)),
        body);
    section.addEventListener('toggle', () => {
        if (!section.open || body.firstChild) return;
        if (entry.childrenTruncated) {
            body.append(el('p', {class: 'detail-note'}, 'Only the latest steps are shown. The rest is in the IDE.'));
        }
        for (const child of children) {
            const element = renderEntry(child);
            if (element) body.append(element);
        }
    });
    return section;
}

function fileChips(entry: ChatEntry): HTMLElement | null {
    if (!entry.files?.length) return null;
    const list = el('ul', {class: 'file-chips', 'aria-label': 'Attached files'});
    for (const file of entry.files) list.append(el('li', {title: file.path}, file.name));
    return list;
}

function bubble(className: string, speaker: string, entry: ChatEntry, ...content: Array<Node | null>): HTMLElement {
    const time = formatTime(entry.ts);
    return el('article', {class: 'msg ' + className},
        el('p', {class: 'msg-meta'},
            el('span', {class: 'msg-speaker'}, speaker),
            time && el('time', {datetime: entry.ts}, time)),
        ...content);
}

function nudgeSpeaker(source: string | undefined): string {
    return !source || source === 'human' ? 'You, while the agent was working' : 'Automatic correction';
}

/**
 * The element for an entry, or `null` for one that has nothing to show (an unknown type, or text
 * that is still empty).
 */
export function renderEntry(entry: ChatEntry): HTMLElement | null {
    switch (entry.type) {
        case 'prompt':
            return bubble('msg-user', 'You', entry,
                el('p', {class: 'msg-text'}, entry.text ?? ''), fileChips(entry));
        case 'text':
            return entry.text ? bubble('msg-agent', 'Agent', entry, markdown(entry.text, 'markdown')) : null;
        case 'thinking':
            return entry.text
                ? el('details', {class: 'chip', 'data-kind': 'thinking'},
                    el('summary', {class: 'chip-summary'}, el('span', {class: 'chip-title'}, 'Thinking')),
                    el('div', {class: 'chip-body'}, el('p', {class: 'msg-text'}, entry.text)))
                : null;
        case 'tool':
            return toolCall(entry);
        case 'subagent':
            return subAgent(entry);
        case 'stats': {
            const parts = statsParts(entry);
            return parts.length ? el('p', {class: 'turn-stats'}, parts.join(' · ')) : null;
        }
        case 'files':
            return fileChips(entry);
        case 'status':
            return el('p', {class: 'chat-note'}, entry.message ?? '');
        case 'separator': {
            const time = formatTime(entry.ts);
            return el('p', {class: 'chat-separator'},
                ['New session', entry.agent, time].filter(Boolean).join(' · '));
        }
        case 'nudge':
            return bubble('msg-user', nudgeSpeaker(entry.source), entry,
                el('p', {class: 'msg-text'}, entry.text ?? ''));
        case 'notice':
            return el('p', {class: 'chat-note', 'data-level': entry.level ?? 'info'}, entry.message ?? '');
        default:
            return null;
    }
}
