import {appContext} from '../context';
import {el} from '../dom';
import {readPreference, savePreference, type ThemePreference} from '../theme';

const THEME_OPTIONS: ReadonlyArray<{ value: ThemePreference; label: string }> = [
    {value: 'system', label: 'Match device'},
    {value: 'light', label: 'Light'},
    {value: 'dark', label: 'Dark'},
];

/** Forgets this device on the server, then returns to the pairing page. */
export async function unpairDevice(
    post: (url: string) => Promise<Response> = url => fetch(url, {method: 'POST'}),
    leave: () => void = () => location.assign('/pair'),
): Promise<void> {
    const response = await post('/api/v1/auth/logout');
    if (!response.ok && response.status !== 401) {
        throw new Error('Unpairing failed: HTTP ' + response.status);
    }
    leave();
}

/** Appearance, this device's pairing, and what version is running. */
export class MoreView extends HTMLElement {
    private unsubscribe: (() => void) | null = null;

    connectedCallback(): void {
        if (this.firstChild) return;
        const version = el('dd', {}, '…');
        const project = el('dd', {}, '…');
        this.append(el('section', {class: 'view'},
            el('h1', {}, 'More'),
            this.appearance(),
            this.device(),
            el('section', {class: 'card', 'aria-labelledby': 'more-about'},
                el('h2', {id: 'more-about'}, 'About'),
                el('dl', {class: 'facts'},
                    el('dt', {}, 'Project'), project,
                    el('dt', {}, 'Plugin version'), version),
                el('p', {}, el('a', {href: '/', target: '_self'}, 'Open the classic web UI'))),
        ));
        this.unsubscribe = appContext().store.subscribe(({state}) => {
            if (!state) return;
            version.textContent = state.version;
            project.textContent = state.project;
        });
    }

    disconnectedCallback(): void {
        this.unsubscribe?.();
        this.unsubscribe = null;
    }

    private appearance(): HTMLElement {
        const current = readPreference();
        const group = el('fieldset', {class: 'choice-group'}, el('legend', {}, 'Theme'));
        for (const option of THEME_OPTIONS) {
            const input = el('input', {type: 'radio', name: 'theme', value: option.value, id: 'theme-' + option.value});
            input.checked = option.value === current;
            input.addEventListener('change', () => savePreference(option.value));
            group.append(el('label', {class: 'choice', for: input.id}, input, el('span', {}, option.label)));
        }
        return el('section', {class: 'card', 'aria-labelledby': 'more-appearance'},
            el('h2', {id: 'more-appearance'}, 'Appearance'), group);
    }

    private device(): HTMLElement {
        const error = el('p', {class: 'form-error', role: 'alert'});
        error.hidden = true;
        const button = el('button', {type: 'button', class: 'button button-danger'}, 'Unpair this device');
        button.addEventListener('click', () => {
            button.disabled = true;
            unpairDevice().catch((cause: unknown) => {
                console.error('[AgentBridge] unpair failed', cause);
                error.textContent = 'Could not unpair this device. Check the connection and try again.';
                error.hidden = false;
                button.disabled = false;
            });
        });
        return el('section', {class: 'card', 'aria-labelledby': 'more-device'},
            el('h2', {id: 'more-device'}, 'This device'),
            el('p', {}, 'This browser is paired with the IDE. Unpairing signs it out; pair again from '
                + 'the Web Access settings in the IDE.'),
            button, error);
    }
}
