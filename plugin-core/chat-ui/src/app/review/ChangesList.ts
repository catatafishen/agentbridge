import {el} from '../dom';
import {type ReviewActions, runAction} from './actions';
import {changesPath, type Review, type ReviewFile, reviewSummary} from './model';

const STATUS_LABELS = {added: 'Added', modified: 'Modified', deleted: 'Deleted'} as const;

/** The name of a file and the folder it is in, so a long path still shows the name first. */
export function splitPath(path: string): { name: string; folder: string } {
    const slash = path.lastIndexOf('/');
    return slash < 0 ? {name: path, folder: ''} : {name: path.slice(slash + 1), folder: path.slice(0, slash)};
}

/** "+12 −3", and the same in words for screen readers. */
export function lineCounts(file: Pick<ReviewFile, 'linesAdded' | 'linesRemoved'>): HTMLElement {
    const lines = (n: number) => n === 1 ? '1 line' : `${n} lines`;
    return el('span', {class: 'line-counts'},
        el('span', {class: 'visually-hidden'}, `${lines(file.linesAdded)} added, ${lines(file.linesRemoved)} removed`),
        el('span', {class: 'count-added', 'aria-hidden': 'true'}, '+' + file.linesAdded),
        el('span', {class: 'count-removed', 'aria-hidden': 'true'}, '−' + file.linesRemoved));
}

export function statusBadges(file: ReviewFile): HTMLElement[] {
    const badges = [el('span', {class: 'badge', 'data-status': file.status}, STATUS_LABELS[file.status])];
    if (file.approved) badges.push(el('span', {class: 'badge', 'data-status': 'approved'}, 'Approved'));
    return badges;
}

/** Every file the agent changed in this session, each linking to its diff. */
export class ChangesList {
    readonly heading = el('h1', {tabindex: '-1'}, 'Changes');
    private readonly summary = el('p', {class: 'view-lead'}, 'Loading changes…');
    private readonly gate = el('p', {class: 'notice gate-notice', hidden: ''},
        'A git operation of the agent is waiting for this review. Approve or revert the pending files to let it go on.');
    private readonly approveAll = el('button', {type: 'button', class: 'button', hidden: ''}, 'Approve all');
    private readonly error = el('p', {class: 'form-error', role: 'alert'});
    private readonly empty = el('p', {class: 'notice', hidden: ''},
        'The agent has not changed any files in this session. Files it edits show up here for review.');
    private readonly list = el('ul', {class: 'change-list'});
    readonly element = el('section', {class: 'view changes'},
        el('div', {class: 'changes-head'}, this.heading, this.approveAll),
        this.summary, this.gate, this.error, this.empty, this.list);

    constructor(actions: ReviewActions, private readonly href: (appPath: string) => string) {
        this.approveAll.addEventListener('click', () => void runAction([this.approveAll], () => actions.approveAll(),
            'Could not approve the changes. Check the connection and try again.', this.showError));
    }

    update(review: Review, loaded: boolean): void {
        const pending = review.items.some(item => !item.approved);
        this.summary.textContent = loaded ? reviewSummary(review.items) : 'Loading changes…';
        this.gate.hidden = !review.gateActive;
        this.approveAll.hidden = !pending;
        this.empty.hidden = !loaded || review.items.length > 0;
        this.list.replaceChildren(...review.items.map(item => this.item(item)));
    }

    /** The link to a file's diff, to move focus back to when returning from it. */
    linkTo(path: string): HTMLAnchorElement | null {
        return [...this.list.querySelectorAll<HTMLAnchorElement>('a[data-path]')]
            .find(link => link.dataset.path === path) ?? null;
    }

    private readonly showError = (message: string | null): void => {
        this.error.textContent = message ?? '';
    };

    private item(file: ReviewFile): HTMLElement {
        const {name, folder} = splitPath(file.path);
        const link = el('a', {class: 'change-link', href: this.href(changesPath(file.path)), 'data-path': file.path},
            el('span', {class: 'change-file'},
                el('span', {class: 'change-name'}, name),
                folder && el('span', {class: 'change-folder'}, folder)),
            el('span', {class: 'change-meta'}, lineCounts(file), ...statusBadges(file)));
        return el('li', {}, link);
    }
}
