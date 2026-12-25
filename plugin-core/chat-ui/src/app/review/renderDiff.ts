import {el} from '../dom';
import {type DiffGap, diffGaps, type FileDiff, gapLabel, gapLines, type NumberedLine, numberLines} from './model';

export interface DiffOptions {
    /** The diff is of the whole file, so it has no gaps to fill. */
    readonly whole?: boolean;
    /**
     * The diff of the whole file, from which the gaps between the hunks are filled; without it
     * a gap is only named by its first line.
     */
    readonly wholeFile?: () => Promise<FileDiff | null>;
}

const GAP_FAILED = 'Could not load these lines. Tap to try again.';

function lineNumber(value: number | null): HTMLElement {
    return el('span', {class: 'diff-num', 'aria-hidden': 'true'}, value === null ? '' : String(value));
}

function line(value: NumberedLine): HTMLElement {
    const marker = {context: ' ', removed: '-', added: '+'}[value.kind];
    return el('div', {class: 'diff-line', 'data-kind': value.kind},
        lineNumber(value.oldLine), lineNumber(value.newLine),
        el('span', {class: 'diff-text'}, marker + value.text));
}

/** A button standing for the unchanged lines of `gap`, replaced by them when tapped. */
function gapRow(gap: DiffGap, wholeFile: () => Promise<FileDiff | null>, region: HTMLElement): HTMLElement {
    const button = el('button', {type: 'button', class: 'diff-gap'}, gapLabel(gap));
    button.addEventListener('click', async () => {
        button.disabled = true;
        try {
            const whole = await wholeFile();
            const lines = whole ? gapLines(whole, gap) : [];
            const rows: HTMLElement[] = lines.map(line);
            if (lines.length < gap.count) {
                rows.push(el('div', {class: 'diff-hunk'},
                    'The rest of these lines are too far into a long file. Open it in the IDE to see them.'));
            }
            button.replaceWith(...rows);
            // The button is gone; keep the keyboard in the diff rather than at the top of the page.
            region.focus();
        } catch (cause) {
            console.error('[AgentBridge] could not load the unchanged lines', cause);
            button.textContent = GAP_FAILED;
            button.disabled = false;
        }
    });
    return button;
}

function changesBody(diff: FileDiff, wholeFile: DiffOptions['wholeFile'], region: HTMLElement): HTMLElement[] {
    const gaps = diffGaps(diff);
    const rows: HTMLElement[] = [];
    const gapOrHeader = (gap: DiffGap | undefined, header: string | null) => {
        if (gap && gap.count > 0 && wholeFile) rows.push(gapRow(gap, wholeFile, region));
        else if (header !== null) rows.push(el('div', {class: 'diff-hunk'}, header));
    };
    diff.hunks.forEach((hunk, i) => {
        gapOrHeader(gaps[i], `Line ${hunk.newStart}`);
        rows.push(...numberLines(hunk).map(line));
    });
    gapOrHeader(gaps[diff.hunks.length], null);
    return rows;
}

/**
 * The changed lines of a file with three lines of context around each change, the unchanged
 * lines between them a tap away; or, with `whole`, every line of the file. Every line keeps its
 * `+` or `-` marker, so the change does not rest on colour alone.
 */
export function renderDiff(diff: FileDiff, options: DiffOptions = {}): HTMLElement {
    if (diff.tooLarge) {
        return el('p', {class: 'notice'}, 'This file is too large to compare here. Open it in the IDE to review it.');
    }
    if (diff.hunks.length === 0) {
        return el('p', {class: 'notice'}, options.whole
            ? 'The file is empty.'
            : 'The text of this file is the same as before the agent changed it.');
    }
    const body = el('div', {class: 'diff-body'});
    // Focusable, so the diff can be scrolled sideways from the keyboard.
    const region = el('div', {
        class: 'diff', role: 'region', tabindex: '0',
        'aria-label': (options.whole ? 'Whole file ' : 'Changes in ') + diff.path,
    }, body);
    if (options.whole) {
        body.append(...diff.hunks.flatMap(numberLines).map(line));
    } else {
        body.append(...changesBody(diff, options.wholeFile, region));
    }
    return el('div', {class: 'diff-wrap'}, region,
        diff.truncated && el('p', {class: 'detail-note'}, options.whole
            ? 'The file is longer than shown here. Open it in the IDE to see the rest.'
            : 'The diff is longer than shown here. Open the file in the IDE to see the rest.'));
}
