import {el} from '../dom';
import {type FileDiff, type NumberedLine, numberLines} from './model';

function lineNumber(value: number | null): HTMLElement {
    return el('span', {class: 'diff-num', 'aria-hidden': 'true'}, value === null ? '' : String(value));
}

function line(value: NumberedLine): HTMLElement {
    const marker = {context: ' ', removed: '-', added: '+'}[value.kind];
    return el('div', {class: 'diff-line', 'data-kind': value.kind},
        lineNumber(value.oldLine), lineNumber(value.newLine),
        el('span', {class: 'diff-text'}, marker + value.text));
}

/**
 * The changed lines of a file with three lines of context around each change. Every line keeps
 * its `+` or `-` marker, so the change does not rest on colour alone.
 */
export function renderDiff(diff: FileDiff): HTMLElement {
    if (diff.tooLarge) {
        return el('p', {class: 'notice'}, 'This file is too large to compare here. Open it in the IDE to review it.');
    }
    if (diff.hunks.length === 0) {
        return el('p', {class: 'notice'}, 'The text of this file is the same as before the agent changed it.');
    }
    const body = el('div', {class: 'diff-body'});
    for (const hunk of diff.hunks) {
        body.append(el('div', {class: 'diff-hunk'}, `Line ${hunk.newStart}`));
        body.append(...numberLines(hunk).map(line));
    }
    return el('div', {class: 'diff-wrap'},
        // Focusable, so the diff can be scrolled sideways from the keyboard.
        el('div', {class: 'diff', role: 'region', tabindex: '0', 'aria-label': 'Changes in ' + diff.path}, body),
        diff.truncated && el('p', {class: 'detail-note'},
            'The diff is longer than shown here. Open the file in the IDE to see the rest.'));
}
