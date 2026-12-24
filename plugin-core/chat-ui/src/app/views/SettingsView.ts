import {ChatActions} from '../chat/actions';
import {appContext} from '../context';
import {el} from '../dom';
import {AgentCard} from '../settings/AgentCard';
import {appearanceCard} from '../settings/AppearanceCard';
import {deviceCard} from '../settings/DeviceCard';
import {OptionsCard} from '../settings/OptionsCard';

/**
 * The connected agent and its options, this device's theme and pairing, and what is running.
 * Settings of the IDE itself stay in the IDE.
 */
export class SettingsView extends HTMLElement {
    private agent: AgentCard | null = null;
    private options: OptionsCard | null = null;
    /** Hidden until the state and the agent's options are in, so the cards below do not jump. */
    private readonly content = el('div', {class: 'settings-cards', hidden: ''});
    private readonly version = el('dd', {}, '…');
    private readonly project = el('dd', {}, '…');
    private unsubscribe: (() => void) | null = null;

    connectedCallback(): void {
        const {router, store, settings} = appContext();
        if (!this.agent || !this.options) {
            const actions = new ChatActions();
            this.agent = new AgentCard({disconnect: () => actions.disconnect(), href: path => router.href(path)});
            this.options = new OptionsCard(settings);
            this.content.append(
                this.agent.element,
                this.options.element,
                appearanceCard(),
                deviceCard(),
                el('section', {class: 'card', 'aria-labelledby': 'settings-about'},
                    el('h2', {id: 'settings-about'}, 'About'),
                    el('dl', {class: 'facts'},
                        el('dt', {}, 'Project'), this.project,
                        el('dt', {}, 'Plugin version'), this.version),
                    el('p', {}, el('a', {href: '/', target: '_self'}, 'Open the classic web UI'))));
            this.append(el('section', {class: 'view'}, el('h1', {}, 'Settings'), this.content));
        }
        const agent = this.agent;
        const options = this.options;
        // The agent's options may have changed in the IDE while the view was away.
        options.reset();
        this.unsubscribe = store.subscribe(({state}) => {
            if (!state) return;
            this.version.textContent = state.version;
            this.project.textContent = state.project;
            agent.update(state);
            void options.update(state).then(() => {
                this.content.hidden = false;
            });
        });
    }

    disconnectedCallback(): void {
        this.unsubscribe?.();
        this.unsubscribe = null;
    }
}
