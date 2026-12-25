import {el} from '../dom';
import {icon} from '../icons';
import {type FileReferences, folderOf} from '../files/model';

/**
 * The button that opens the project's files and the files picked there, each a chip with a
 * button to remove it. They go with the next prompt as whole files.
 */
export class ReferenceTray {
    readonly button = el('button', {
        type: 'button', class: 'button button-quiet attach-button', title: 'Reference project files',
    }, icon('folder'), el('span', {class: 'visually-hidden'}, 'Reference project files'));
    readonly element = el('ul', {class: 'attachment-list', 'aria-label': 'Referenced project files'});
    private available = true;
    private count = 0;

    constructor(private readonly references: FileReferences, open: () => void) {
        this.element.hidden = true;
        this.button.addEventListener('click', open);
        references.subscribe(paths => this.render(paths));
    }

    /** Shows or hides the button and the chips; the files stay referenced while hidden. */
    setAvailable(available: boolean): void {
        this.available = available;
        this.button.hidden = !available;
        this.showList();
    }

    private render(paths: readonly string[]): void {
        this.count = paths.length;
        this.element.replaceChildren(...paths.map(path => {
            const name = path.slice(path.lastIndexOf('/') + 1);
            const remove = el('button', {
                type: 'button',
                class: 'attachment-remove',
                'aria-label': `Remove ${name}`
            }, '×');
            remove.addEventListener('click', () => {
                this.references.set(path, false);
                this.button.focus();
            });
            return el('li', {class: 'attachment', 'data-state': 'ready', title: path},
                el('span', {class: 'attachment-name'}, name),
                el('span', {class: 'attachment-status'}, folderOf(path) || 'Project folder'),
                remove);
        }));
        this.showList();
    }

    private showList(): void {
        this.element.hidden = this.count === 0 || !this.available;
    }
}
