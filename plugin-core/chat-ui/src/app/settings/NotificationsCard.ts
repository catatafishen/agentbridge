import {el} from '../dom';
import type {DevicePush, PushState} from '../push/DevicePush';

/** What the card says in each state, and the button it offers, if any. */
export function notificationsCopy(state: PushState): { text: string; button: string | null } {
    switch (state) {
        case 'insecure':
            return {
                text: 'Notifications need HTTPS. Turn on HTTPS in the Web Access settings in the IDE, '
                    + 'install its certificate on this device, and open this page over https.',
                button: null,
            };
        case 'unsupported':
            return {
                text: 'This browser cannot receive notifications. On an iPhone or iPad, add this page to '
                    + 'the Home Screen and open it from there.',
                button: null,
            };
        case 'blocked':
            return {
                text: 'Notifications are blocked for this site. Allow them in the browser\'s site settings, '
                    + 'then come back here.',
                button: null,
            };
        case 'off':
            return {
                text: 'Get a notification on this device when the agent asks for permission or asks you '
                    + 'something, finishes a turn, or has edits to review, even with this page closed.',
                button: 'Turn on notifications',
            };
        case 'on':
            return {
                text: 'This device is notified when the agent asks for permission or asks you something, '
                    + 'finishes a turn, or has edits to review. Notifications say only what happened; '
                    + 'the details stay on your network.',
                button: 'Turn off notifications',
            };
    }
}

/** Whether this browser gets push notifications, and a button to change it. */
export class NotificationsCard {
    readonly element: HTMLElement;
    private readonly text = el('p', {}, 'Checking whether this browser can receive notifications…');
    private readonly button = el('button', {type: 'button', class: 'button'});
    private readonly error = el('p', {class: 'form-error', role: 'alert'});
    private state: PushState | null = null;

    constructor(private readonly push: DevicePush) {
        this.button.hidden = true;
        this.error.hidden = true;
        this.button.addEventListener('click', () => void this.toggle());
        this.element = el('section', {class: 'card', 'aria-labelledby': 'settings-notifications'},
            el('h2', {id: 'settings-notifications'}, 'Notifications'),
            this.text, this.button, this.error);
    }

    /** Reads the current state; the browser may have changed it while the view was away. */
    async refresh(): Promise<void> {
        try {
            this.show(await this.push.state());
        } catch (cause) {
            console.error('[AgentBridge] reading the notification state failed', cause);
            this.fail('Could not read whether notifications are on. Reload the page to try again.');
        }
    }

    private async toggle(): Promise<void> {
        const turningOn = this.state !== 'on';
        this.button.disabled = true;
        this.error.hidden = true;
        try {
            if (turningOn) {
                this.show(await this.push.enable());
            } else {
                await this.push.disable();
                this.show('off');
            }
        } catch (cause) {
            console.error('[AgentBridge] changing notifications failed', cause);
            this.fail(turningOn
                ? 'Could not turn on notifications. Check the connection to the IDE and try again.'
                : 'Could not turn off notifications. Check the connection to the IDE and try again.');
        } finally {
            this.button.disabled = false;
        }
    }

    private show(state: PushState): void {
        this.state = state;
        const copy = notificationsCopy(state);
        this.text.textContent = copy.text;
        this.button.hidden = copy.button === null;
        this.button.textContent = copy.button ?? '';
    }

    private fail(message: string): void {
        this.error.textContent = message;
        this.error.hidden = false;
    }
}
