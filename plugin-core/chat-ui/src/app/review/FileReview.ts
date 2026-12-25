import {el} from '../dom';
import {type ReviewActions, runAction} from './actions';
import {lineCounts, splitPath, statusBadges} from './ChangesList';
import {type FileDiff, revertChoices, type RevertMode, type ReviewFile} from './model';
import {renderDiff} from './renderDiff';

const REVERT_HINT = 'The file goes back to how it was before the agent changed it. The reason, if you give '
    + 'one, is sent to the agent so it can try another way.';
const REVERT_HINT_GATE = 'A git operation of the agent is waiting for this review. Keep reviewing to queue '
    + 'this revert and go on with other files, or send now to stop the operation with every queued revert.';
const CONNECTION_HINT = 'Check the connection and try again.';

export interface FileReviewDeps {
    readonly actions: ReviewActions;
    /** `whole` asks for every line of the file rather than the changes with some context. */
    readonly loadDiff: (path: string, whole: boolean) => Promise<FileDiff | null>;
    /** The URL of an app path. */
    readonly href: (appPath: string) => string;
    /** Goes back to the list, after the file was reverted. */
    readonly back: () => void;
}

/** One changed file: its diff, and the buttons to approve or revert it. */
export class FileReview {
    readonly heading = el('h1', {class: 'file-title', tabindex: '-1'});
    private readonly folder = el('p', {class: 'change-folder'});
    private readonly meta = el('p', {class: 'change-meta'});
    private readonly approve = el('button', {type: 'button', class: 'button'}, 'Approve');
    private readonly openRevert = el('button', {type: 'button', class: 'button button-quiet'}, 'Revert…');
    private readonly toolbar = el('div', {class: 'card-actions file-actions'}, this.approve, this.openRevert);
    private readonly error = el('p', {class: 'form-error', role: 'alert'});
    private readonly reason = el('textarea', {
        id: 'revert-reason', class: 'text-input revert-reason', rows: '3', maxlength: '2000',
    });
    private readonly revertHint = el('p', {class: 'detail-note'});
    private readonly revertButtons = el('div', {class: 'card-actions'});
    private readonly revertError = el('p', {class: 'form-error', role: 'alert'});
    private readonly revertForm = el('section', {
            class: 'card revert-form',
            'aria-labelledby': 'revert-title',
            hidden: ''
        },
        el('h2', {id: 'revert-title'}, 'Revert this file?'), this.revertHint,
        el('label', {for: 'revert-reason'}, 'What should the agent do differently? (optional)'),
        this.reason, this.revertButtons, this.revertError);
    private readonly wholeToggle = el('button', {
        type: 'button', class: 'button button-quiet', 'aria-pressed': 'false',
    }, 'Whole file');
    private readonly diffBox = el('div', {class: 'diff-box'});
    private readonly missing = el('p', {class: 'notice', hidden: ''},
        'This file is no longer among the agent’s changes. It may have been reverted, or the session ended.');
    private readonly details = el('div', {class: 'file-details'},
        this.meta, this.toolbar, this.error, this.revertForm,
        el('div', {class: 'diff-toolbar'}, this.wholeToggle), this.diffBox);
    readonly element: HTMLElement;

    private shownPath: string | null = null;
    private file: ReviewFile | undefined;
    private gateActive: boolean | null = null;
    /** Which edit of which file the diff on screen shows, so it is fetched once per edit. */
    private diffKey = '';
    private diffRequest = 0;
    /** Every line of the file is shown, not only the changes; kept from file to file. */
    private whole = false;
    /** The whole file of the edit on screen, fetched once for both the switch and the gaps. */
    private wholeDiff: Promise<FileDiff | null> | null = null;

    constructor(private readonly deps: FileReviewDeps) {
        this.element = el('section', {class: 'view file-review'},
            el('a', {class: 'back-link', href: deps.href('/changes')}, '← All changes'),
            el('div', {}, this.heading, this.folder), this.missing, this.details);
        this.approve.addEventListener('click', () => this.toggleApproval());
        this.openRevert.addEventListener('click', () => {
            this.revertForm.hidden = false;
            this.openRevert.hidden = true;
            this.reason.focus();
        });
        this.wholeToggle.addEventListener('click', () => {
            this.whole = !this.whole;
            this.wholeToggle.setAttribute('aria-pressed', String(this.whole));
            if (this.file) void this.loadDiff(this.file.path);
        });
    }

    /** Shows `path`; `file` is its entry in the review, if it still has one. */
    show(path: string, file: ReviewFile | undefined, loaded: boolean, gateActive: boolean): void {
        if (path !== this.shownPath) {
            this.shownPath = path;
            this.resetForm();
            this.diffKey = '';
            this.diffBox.replaceChildren();
        }
        this.file = file;
        const {name, folder} = splitPath(path);
        this.heading.textContent = name;
        this.folder.textContent = folder;
        this.folder.hidden = folder === '';
        this.missing.hidden = !loaded || file !== undefined;
        this.details.hidden = file === undefined;
        if (!file) return;
        this.meta.replaceChildren(lineCounts(file), ...statusBadges(file));
        this.approve.textContent = file.approved ? 'Undo approval' : 'Approve';
        this.approve.className = file.approved ? 'button button-quiet' : 'button';
        this.showRevertChoices(gateActive);
        const key = file.path + '\n' + file.lastEdited;
        if (key !== this.diffKey) {
            this.diffKey = key;
            this.wholeDiff = null;
            void this.loadDiff(file.path);
        }
    }

    private resetForm(): void {
        this.reason.value = '';
        this.revertForm.hidden = true;
        this.openRevert.hidden = false;
        this.error.textContent = '';
        this.revertError.textContent = '';
    }

    private showRevertChoices(gateActive: boolean): void {
        if (gateActive === this.gateActive) return;
        this.gateActive = gateActive;
        this.revertHint.textContent = gateActive ? REVERT_HINT_GATE : REVERT_HINT;
        const cancel = el('button', {type: 'button', class: 'button button-quiet'}, 'Cancel');
        cancel.addEventListener('click', () => {
            this.revertForm.hidden = true;
            this.openRevert.hidden = false;
            this.openRevert.focus();
        });
        const choices = revertChoices(gateActive).map(choice => {
            const button = el('button', {type: 'button', class: 'button button-danger'}, choice.label);
            button.addEventListener('click', () => void this.revert(choice.mode));
            return button;
        });
        this.revertButtons.replaceChildren(...choices, cancel);
    }

    private toggleApproval(): void {
        const file = this.file;
        if (!file) return;
        const {actions} = this.deps;
        void runAction([this.approve],
            () => file.approved ? actions.unapprove(file.path) : actions.approve(file.path),
            'Could not change the approval. ' + CONNECTION_HINT,
            message => this.error.textContent = message ?? '');
    }

    private async revert(mode: RevertMode): Promise<void> {
        const file = this.file;
        if (!file) return;
        const buttons = [...this.revertButtons.querySelectorAll('button')];
        const done = await runAction(buttons, () => this.deps.actions.revert(file.path, this.reason.value, mode),
            'Could not revert the file. ' + CONNECTION_HINT,
            message => this.revertError.textContent = message ?? '');
        if (done) {
            this.resetForm();
            this.deps.back();
        }
    }

    private async loadDiff(path: string): Promise<void> {
        const request = ++this.diffRequest;
        if (!this.diffBox.firstChild) this.diffBox.replaceChildren(el('p', {class: 'detail-note'}, 'Loading the diff…'));
        try {
            const whole = this.whole;
            const diff = whole ? await this.wholeFile(path) : await this.deps.loadDiff(path, false);
            if (request !== this.diffRequest) return;
            // Not found means the file left the review; the next review event says so.
            this.diffBox.replaceChildren(diff ? renderDiff(diff, {whole, wholeFile: () => this.wholeFile(path)}) : '');
        } catch (cause) {
            if (request !== this.diffRequest) return;
            console.error('[AgentBridge] could not load the diff', cause);
            const retry = el('button', {type: 'button', class: 'button button-quiet'}, 'Try again');
            retry.addEventListener('click', () => void this.loadDiff(path));
            this.diffBox.replaceChildren(el('div', {class: 'notice'},
                el('p', {}, 'Could not load the diff. ' + CONNECTION_HINT), retry));
        }
    }

    private wholeFile(path: string): Promise<FileDiff | null> {
        if (!this.wholeDiff) {
            const loading = this.deps.loadDiff(path, true);
            this.wholeDiff = loading;
            // A failed fetch is not kept, so trying again fetches again.
            loading.catch(() => {
                if (this.wholeDiff === loading) this.wholeDiff = null;
            });
        }
        return this.wholeDiff;
    }
}
