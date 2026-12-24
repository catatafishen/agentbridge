import {el} from '../dom';
import {isCommandPrefix, matchCommands, type SlashCommand} from './commands';

export interface CommandSource {
    list(): Promise<SlashCommand[]>;
}

const LIST_ID = 'composer-commands';

/**
 * The list of slash commands under the message box while one is being typed. The commands are
 * read when the user types `/`, so ones the agent announced since then are offered next time.
 * Arrow keys move through the list, Enter or Tab picks, Escape closes it; focus stays in the box,
 * which names the highlighted command through `aria-activedescendant`.
 */
export class SlashCompletion {
    readonly element = el('ul', {id: LIST_ID, class: 'command-list', role: 'listbox', 'aria-label': 'Commands'});
    private commands: readonly SlashCommand[] | null = null;
    private matches: SlashCommand[] = [];
    private active = 0;
    private loadId = 0;

    constructor(private readonly input: HTMLTextAreaElement, private readonly source: CommandSource) {
        this.element.hidden = true;
        input.setAttribute('aria-autocomplete', 'list');
        input.addEventListener('input', () => this.refresh());
        input.addEventListener('blur', () => this.close());
        // Keeps focus in the box when an option is pressed, so the click lands and typing can go on.
        this.element.addEventListener('mousedown', event => event.preventDefault());
    }

    /** Whether the list is showing. */
    get open(): boolean {
        return !this.element.hidden;
    }

    /**
     * Handles a key pressed in the box while the list shows. Returns whether it was used, in which
     * case the box must not act on it too (Enter must pick, not send).
     */
    handleKey(event: KeyboardEvent): boolean {
        if (!this.open || event.isComposing) return false;
        switch (event.key) {
            case 'ArrowDown':
                this.highlight((this.active + 1) % this.matches.length);
                break;
            case 'ArrowUp':
                this.highlight((this.active - 1 + this.matches.length) % this.matches.length);
                break;
            case 'Escape':
                this.close();
                break;
            case 'Enter':
            case 'Tab': {
                if (event.shiftKey) return false;
                // A command typed out in full is sent as it is.
                if (event.key === 'Enter' && this.matches[this.active].name === this.input.value) {
                    this.close();
                    return false;
                }
                this.pick(this.matches[this.active]);
                break;
            }
            default:
                return false;
        }
        event.preventDefault();
        return true;
    }

    /** Closes the list and forgets the commands, as after sending. */
    reset(): void {
        this.commands = null;
        this.loadId++;
        this.close();
    }

    private refresh(): void {
        const text = this.input.value;
        if (!isCommandPrefix(text)) {
            this.reset();
            return;
        }
        if (this.commands === null) {
            this.load();
            return;
        }
        this.show(matchCommands(text, this.commands));
    }

    private load(): void {
        const id = ++this.loadId;
        this.commands = [];
        this.source.list()
            .then(commands => {
                if (id !== this.loadId) return;
                this.commands = commands;
                this.refresh();
            })
            .catch((cause: unknown) => {
                // Completion is a convenience: the command can still be typed and sent without it.
                console.warn('[AgentBridge] could not read the slash commands', cause);
            });
    }

    private show(matches: SlashCommand[]): void {
        this.matches = matches;
        if (matches.length === 0) {
            this.close();
            return;
        }
        this.element.replaceChildren(...matches.map((command, index) => {
            const option = el('li', {id: `${LIST_ID}-${index}`, class: 'command-option', role: 'option'},
                el('span', {class: 'command-name'}, command.name),
                el('span', {class: 'command-description'}, command.description));
            option.addEventListener('click', () => this.pick(command));
            return option;
        }));
        this.element.hidden = false;
        this.input.setAttribute('aria-controls', LIST_ID);
        this.highlight(0);
    }

    private highlight(index: number): void {
        this.active = index;
        const options = Array.from(this.element.children);
        options.forEach((option, i) => option.setAttribute('aria-selected', String(i === index)));
        this.input.setAttribute('aria-activedescendant', options[index].id);
        options[index].scrollIntoView?.({block: 'nearest'});
    }

    private pick(command: SlashCommand): void {
        this.input.value = command.name + ' ';
        this.close();
        this.input.focus();
    }

    private close(): void {
        this.element.hidden = true;
        this.element.replaceChildren();
        this.matches = [];
        this.input.removeAttribute('aria-controls');
        this.input.removeAttribute('aria-activedescendant');
    }
}
