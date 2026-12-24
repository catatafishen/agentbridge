import {el} from '../dom';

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

/** This browser's pairing with the IDE, and a way to end it. */
export function deviceCard(): HTMLElement {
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
    return el('section', {class: 'card', 'aria-labelledby': 'settings-device'},
        el('h2', {id: 'settings-device'}, 'This device'),
        el('p', {}, 'This browser is paired with the IDE. Unpairing signs it out; pair again from '
            + 'the Web Access settings in the IDE.'),
        button, error);
}
