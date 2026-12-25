/**
 * The files the agent changed, as `GET /api/v1/review` and the `review` event send them, and the
 * diff of one file (`GET /api/v1/review/diff`). Files are named by project-relative path.
 */

export type FileStatus = 'added' | 'modified' | 'deleted';

export interface ReviewFile {
    readonly path: string;
    readonly status: FileStatus;
    /** The user has accepted the change; it stays listed until the session ends. */
    readonly approved: boolean;
    readonly linesAdded: number;
    readonly linesRemoved: number;
    /** When the agent last edited it, in epoch milliseconds. */
    readonly lastEdited: number;
}

export interface Review {
    readonly items: readonly ReviewFile[];
    /** A git operation of the agent waits until the pending changes are reviewed. */
    readonly gateActive: boolean;
}

export interface DiffHunk {
    /** 1-based line numbers where the hunk starts, before and after the change. */
    readonly oldStart: number;
    readonly newStart: number;
    /** Each line starts with ' ', '-' or '+', as in a unified diff. */
    readonly lines: readonly string[];
}

export interface FileDiff extends ReviewFile {
    readonly hunks: readonly DiffHunk[];
    /** Only the start of a long diff was sent. */
    readonly truncated: boolean;
    /** The file is too large to compare at all. */
    readonly tooLarge: boolean;
    /** Lines of the text before the agent's edits, and of the current text. */
    readonly oldLineCount: number;
    readonly newLineCount: number;
}

/** Unchanged lines a diff of the changes leaves out, by their numbers in the old text. */
export interface DiffGap {
    readonly oldStart: number;
    readonly count: number;
}

export type RevertMode = 'revert' | 'continue' | 'send-now';

export interface RevertChoice {
    readonly mode: RevertMode;
    readonly label: string;
}

export const EMPTY_REVIEW: Review = {items: [], gateActive: false};

const STATUSES: ReadonlySet<string> = new Set<FileStatus>(['added', 'modified', 'deleted']);

function isCount(value: unknown): value is number {
    return typeof value === 'number' && Number.isInteger(value) && value >= 0;
}

function parseFile(value: unknown): ReviewFile {
    const v = value as Partial<Record<keyof ReviewFile, unknown>> | null;
    if (!v || typeof v.path !== 'string' || typeof v.status !== 'string' || !STATUSES.has(v.status)
        || typeof v.approved !== 'boolean' || !isCount(v.linesAdded) || !isCount(v.linesRemoved)
        || typeof v.lastEdited !== 'number') {
        throw new TypeError('Malformed changed file: ' + JSON.stringify(value));
    }
    return {
        path: v.path,
        status: v.status as FileStatus,
        approved: v.approved,
        linesAdded: v.linesAdded,
        linesRemoved: v.linesRemoved,
        lastEdited: v.lastEdited,
    };
}

export function parseReview(value: unknown): Review {
    const v = value as { items?: unknown; gateActive?: unknown } | null;
    if (!v || !Array.isArray(v.items) || typeof v.gateActive !== 'boolean') {
        throw new TypeError('Malformed review: ' + JSON.stringify(value));
    }
    return {items: v.items.map(parseFile), gateActive: v.gateActive};
}

function parseHunk(value: unknown): DiffHunk {
    const v = value as Partial<Record<keyof DiffHunk, unknown>> | null;
    if (!v || !isCount(v.oldStart) || !isCount(v.newStart) || !Array.isArray(v.lines)
        || !v.lines.every(line => typeof line === 'string' && ' -+'.includes(line.charAt(0)) && line !== '')) {
        throw new TypeError('Malformed diff hunk: ' + JSON.stringify(value));
    }
    return {oldStart: v.oldStart, newStart: v.newStart, lines: v.lines as string[]};
}

export function parseDiff(value: unknown): FileDiff {
    const v = value as Partial<Record<keyof FileDiff, unknown>> | null;
    if (!v || !Array.isArray(v.hunks) || typeof v.truncated !== 'boolean' || typeof v.tooLarge !== 'boolean'
        || !isCount(v.oldLineCount) || !isCount(v.newLineCount)) {
        throw new TypeError('Malformed diff: ' + JSON.stringify(value));
    }
    return {
        ...parseFile(value),
        hunks: v.hunks.map(parseHunk),
        truncated: v.truncated,
        tooLarge: v.tooLarge,
        oldLineCount: v.oldLineCount,
        newLineCount: v.newLineCount,
    };
}

function oldLinesOf(hunk: DiffHunk): number {
    return hunk.lines.filter(line => line.charAt(0) !== '+').length;
}

/**
 * The unchanged lines before each hunk and after the last, so `gaps[i]` comes before
 * `hunks[i]` and the last entry ends the file. After a truncated diff the end is unknown, so
 * there is no last gap; a gap without lines has a count of 0.
 */
export function diffGaps(diff: FileDiff): DiffGap[] {
    const gaps: DiffGap[] = [];
    let covered = 0;
    for (const hunk of diff.hunks) {
        gaps.push({oldStart: covered + 1, count: Math.max(0, hunk.oldStart - covered - 1)});
        covered = hunk.oldStart + oldLinesOf(hunk) - 1;
    }
    if (!diff.truncated) gaps.push({oldStart: covered + 1, count: Math.max(0, diff.oldLineCount - covered)});
    return gaps;
}

/**
 * The lines of `gap` taken from the diff of the whole file, numbered on both sides. Fewer than
 * `gap.count` come back when the whole file was too long to send in full.
 */
export function gapLines(whole: FileDiff, gap: DiffGap): NumberedLine[] {
    const end = gap.oldStart + gap.count;
    return whole.hunks.flatMap(numberLines).filter(line =>
        line.kind === 'context' && line.oldLine !== null && line.oldLine >= gap.oldStart && line.oldLine < end);
}

/** "Show 12 unchanged lines (5–16)". */
export function gapLabel(gap: DiffGap): string {
    if (gap.count === 1) return `Show unchanged line ${gap.oldStart}`;
    return `Show ${gap.count} unchanged lines (${gap.oldStart}–${gap.oldStart + gap.count - 1})`;
}

/**
 * How a revert can be sent, as the IDE's revert dialog offers it. While a git operation waits for
 * the review, a revert can be queued so more files can be rejected, or sent at once; otherwise
 * the reason goes to the agent straight away.
 */
export function revertChoices(gateActive: boolean): readonly RevertChoice[] {
    if (!gateActive) return [{mode: 'revert', label: 'Revert'}];
    return [
        {mode: 'continue', label: 'Revert and keep reviewing'},
        {mode: 'send-now', label: 'Revert and send to agent now'},
    ];
}

/** The app path of a file's review page, below `/changes`. */
export function changesPath(path: string): string {
    return '/changes/' + path.split('/').map(encodeURIComponent).join('/');
}

export type LineKind = 'context' | 'removed' | 'added';

export interface NumberedLine {
    readonly kind: LineKind;
    /** The line without its leading marker. */
    readonly text: string;
    /** Its number before the change; null for an added line. */
    readonly oldLine: number | null;
    /** Its number after the change; null for a removed line. */
    readonly newLine: number | null;
}

const KINDS: Readonly<Record<string, LineKind>> = {' ': 'context', '-': 'removed', '+': 'added'};

/** Gives each line of a hunk its number in the old and the new text. */
export function numberLines(hunk: DiffHunk): NumberedLine[] {
    let oldLine = hunk.oldStart;
    let newLine = hunk.newStart;
    return hunk.lines.map(line => {
        const kind = KINDS[line.charAt(0)];
        const text = line.slice(1);
        if (kind === 'added') return {kind, text, oldLine: null, newLine: newLine++};
        if (kind === 'removed') return {kind, text, oldLine: oldLine++, newLine: null};
        return {kind, text, oldLine: oldLine++, newLine: newLine++};
    });
}

/** "3 files to review", or how many are approved once all are. */
export function reviewSummary(items: readonly ReviewFile[]): string {
    const pending = items.filter(item => !item.approved).length;
    const files = (n: number) => n === 1 ? '1 file' : `${n} files`;
    if (items.length === 0) return 'No changes to review';
    if (pending === 0) return `${files(items.length)} changed, all approved`;
    return `${files(pending)} to review` + (pending < items.length ? ` of ${items.length}` : '');
}
