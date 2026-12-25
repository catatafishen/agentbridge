import {appContext} from '../context';
import {ReviewActions} from '../review/actions';
import {ChangesList} from '../review/ChangesList';
import {FileReview} from '../review/FileReview';
import {EMPTY_REVIEW, type Review} from '../review/model';
import type {RouteMatch} from '../router';

const LIST_PATH = '/changes';

/**
 * The files the agent changed. `/changes` lists them; `/changes/<path>` shows one file's diff,
 * where it is approved or reverted, so each file has a link of its own and Back returns to the
 * list.
 */
export class ChangesView extends HTMLElement {
    private readonly actions = new ReviewActions();
    private list: ChangesList | null = null;
    private file: FileReview | null = null;
    private readonly cleanups: Array<() => void> = [];
    private review: Review = EMPTY_REVIEW;
    private loaded = false;
    /** The file shown, or '' for the list; null before the first render. */
    private path: string | null = null;

    connectedCallback(): void {
        const {router, review} = appContext();
        if (!this.list || !this.file) {
            const href = (appPath: string) => router.href(appPath);
            this.list = new ChangesList(this.actions, href);
            this.file = new FileReview({
                actions: this.actions,
                loadDiff: (path, whole) => review.diff(path, whole),
                href,
                back: () => router.navigate(LIST_PATH),
            });
            this.append(this.list.element, this.file.element);
        }
        this.cleanups.push(
            router.subscribe(match => this.showPath(match)),
            review.subscribe((value, loaded) => {
                this.review = value;
                this.loaded = loaded;
                this.render();
            }),
        );
        this.showPath(router.current().match);
    }

    disconnectedCallback(): void {
        for (const cleanup of this.cleanups.splice(0)) cleanup();
    }

    private showPath(match: RouteMatch | null): void {
        if (match?.route.path !== LIST_PATH) return;
        const path = match.rest.join('/');
        if (path === this.path) return;
        const previous = this.path;
        this.path = path;
        this.render();
        // Within this view the shell does not move focus, so do it here; not on the first render.
        if (previous === null || !this.list || !this.file) return;
        if (path) this.file.heading.focus();
        else (this.list.linkTo(previous) ?? this.list.heading).focus();
    }

    private render(): void {
        if (!this.list || !this.file || this.path === null) return;
        const path = this.path;
        this.list.element.hidden = path !== '';
        this.file.element.hidden = path === '';
        if (path) {
            const item = this.review.items.find(candidate => candidate.path === path);
            this.file.show(path, item, this.loaded, this.review.gateActive);
        } else {
            this.list.update(this.review, this.loaded);
        }
    }
}
