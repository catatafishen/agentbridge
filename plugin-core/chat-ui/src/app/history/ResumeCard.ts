import {el} from '../dom';
import {SETTINGS_PATH} from '../settings/model';
import type {AppState, Choice} from '../store';

/**
 * What the card offers for a session:
 * - `offer`: no agent is connected, so one can be connected to continue this session;
 * - `current`: an agent is connected and continues this session already;
 * - `busy`: an agent is connected to another session, which it has to leave first;
 * - `hidden`: the IDE's state is not known yet.
 */
export type ResumeOffer = 'offer' | 'current' | 'busy' | 'hidden';

/** A session is picked when an agent connects, so one can only be resumed while none is connected. */
export function resumeOffer(state: AppState | null, current: boolean): ResumeOffer {
    if (!state) return 'hidden';
    if (!state.connected) return 'offer';
    return current ? 'current' : 'busy';
}

/** The agent to preselect: the one that worked on the session, if it is still set up. */
export function preferredProfile(profiles: readonly Choice[], agentName: string): string {
    return (profiles.find(profile => profile.name === agentName) ?? profiles[0])?.id ?? '';
}

export interface ResumeCardDeps {
    resume(sessionId: string, profileId: string): Promise<void>;

    /** Opens the chat, where the agent's connection and the resumed session show. */
    openChat(): void;

    href(appPath: string): string;
}

/** Continues a session from the history: picks an agent and connects it to this session. */
export class ResumeCard {
    readonly element: HTMLElement;
    private readonly select = el('select', {id: 'resume-agent', class: 'text-input'});
    private readonly button = el('button', {type: 'submit', class: 'button'}, 'Resume');
    private readonly message = el('p', {class: 'form-error', role: 'alert'});
    private readonly form: HTMLFormElement;
    private readonly title = el('h2', {id: 'resume-title'}, 'Resume this session');
    private readonly note = el('p', {class: 'detail-note'});
    private readonly nextStep: HTMLElement;
    private profiles: readonly Choice[] = [];
    private session: { id: string; agent: string; current: boolean } | null = null;
    private state: AppState | null = null;

    constructor(private readonly deps: ResumeCardDeps) {
        this.form = el('form', {class: 'connect-form'},
            el('label', {for: 'resume-agent'}, 'Agent'), this.select, this.button);
        this.form.addEventListener('submit', event => {
            event.preventDefault();
            void this.resume();
        });
        this.nextStep = el('a', {href: deps.href('/chat')}, 'Open Chat');
        this.element = el('section', {class: 'card resume-card', 'aria-labelledby': 'resume-title'},
            this.title, this.note, this.form, this.nextStep, this.message);
        this.element.hidden = true;
    }

    /** The session on screen, or null while none is. */
    showSession(session: { id: string; agent: string; current: boolean } | null): void {
        this.session = session;
        this.message.textContent = '';
        this.button.disabled = false;
        this.button.textContent = 'Resume';
        this.profiles = [];
        this.render();
    }

    updateState(state: AppState | null): void {
        this.state = state;
        this.render();
    }

    private render(): void {
        const offer = this.session ? resumeOffer(this.state, this.session.current) : 'hidden';
        this.element.hidden = offer === 'hidden';
        this.form.hidden = offer !== 'offer';
        this.nextStep.hidden = offer === 'offer';
        this.title.textContent = offer === 'current' ? 'Continued in Chat' : 'Resume this session';
        if (offer === 'offer') {
            this.note.textContent = 'Connect an agent that continues where this session left off.';
            this.showProfiles(this.state?.profiles ?? []);
        } else if (offer === 'current') {
            this.note.textContent = 'The connected agent continues this session.';
            this.nextStep.textContent = 'Open Chat';
            this.nextStep.setAttribute('href', this.deps.href('/chat'));
        } else if (offer === 'busy') {
            this.note.textContent = 'An agent is connected to another session. Disconnect it in Settings to resume this one.';
            this.nextStep.textContent = 'Open Settings';
            this.nextStep.setAttribute('href', this.deps.href(SETTINGS_PATH));
        }
    }

    private showProfiles(profiles: readonly Choice[]): void {
        if (profiles === this.profiles || !this.session) return;
        // A new list replaces the options; the agent already picked stays picked when it is still there.
        const picked = this.profiles.length > 0 ? this.select.value : '';
        this.profiles = profiles;
        this.select.replaceChildren(...profiles.map(profile => el('option', {value: profile.id}, profile.name)));
        this.select.value = profiles.some(profile => profile.id === picked)
            ? picked : preferredProfile(profiles, this.session.agent);
        this.button.disabled = profiles.length === 0;
        this.message.textContent = profiles.length === 0
            ? 'No agents are set up. Add one in the plugin settings in the IDE.' : '';
    }

    private async resume(): Promise<void> {
        const session = this.session;
        if (!session || !this.select.value) return;
        this.message.textContent = '';
        this.button.disabled = true;
        this.button.textContent = 'Resuming…';
        try {
            await this.deps.resume(session.id, this.select.value);
            this.deps.openChat();
        } catch (cause) {
            console.error('[AgentBridge] could not resume a session', cause);
            this.button.disabled = false;
            this.button.textContent = 'Resume';
            this.message.textContent = 'Could not resume this session. Make sure no agent is connected, then try again.';
        }
    }
}
