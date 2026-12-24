/**
 * How a tool call's chip looks, decided the way the IDE's chat decides it (`ToolChipComponent.kt`
 * and `NativeChatColors.kindColor`). Pure, so it is tested without a page.
 */

/** The longest chip label, as in the IDE; the rest is in the opened chip. */
export const MAX_LABEL = 50;

/** The colour group of a tool kind; tokens.css has a `--kind-<group>` for each. */
export type ChipKind = 'read' | 'search' | 'edit' | 'execute' | 'other';

export function chipKind(kind: string | null | undefined): ChipKind {
    switch (kind) {
        case 'read':
            return 'read';
        case 'search':
            return 'search';
        case 'edit':
        case 'write':
        case 'delete':
        case 'move':
            return 'edit';
        case 'execute':
            return 'execute';
        default:
            return 'other';
    }
}

/**
 * The status mark: a spinner while it runs; when done, a filled circle for a tool this plugin ran
 * and an outlined one for the agent's own; a circle with a quarter missing when it failed or was
 * denied, again filled or outlined.
 */
export type StatusMark = 'spinner' | 'filled' | 'outline' | 'filled-broken' | 'outline-broken';

export function statusMark(status: string | null | undefined, ownTool: boolean): StatusMark {
    switch (status?.toLowerCase()) {
        case undefined:
        case 'running':
        case 'pending':
            return 'spinner';
        case 'complete':
        case 'completed':
        case 'success':
        case 'done':
            return ownTool ? 'filled' : 'outline';
        default:
            return ownTool ? 'filled-broken' : 'outline-broken';
    }
}

const STATUS_LABELS: Record<string, string> = {
    pending: 'Waiting',
    running: 'Running',
    complete: 'Done',
    completed: 'Done',
    success: 'Done',
    done: 'Done',
    failed: 'Failed',
    denied: 'Denied',
};

/** The status in words, for screen readers and the tooltip. An unknown one is shown as the server named it. */
export function statusLabel(status: string | null | undefined): string {
    if (!status) return 'Running';
    return STATUS_LABELS[status.toLowerCase()] ?? status;
}

export function chipLabel(title: string): string {
    return title.length > MAX_LABEL ? title.slice(0, MAX_LABEL - 1) + '…' : title;
}
