import {el} from '../dom';

/** An address below `/app` that no view has. */
export class NotFoundView extends HTMLElement {
    connectedCallback(): void {
        if (this.firstChild) return;
        this.append(el('section', {class: 'view'},
            el('h1', {}, 'Page not found'),
            el('p', {class: 'view-lead'}, 'There is nothing at this address. Use the navigation to pick a view.'),
        ));
    }
}
