/**
 * Turns push notifications on and off for this browser: the permission, the browser's push
 * subscription and the server's record of it.
 */
import type {PushApi} from './PushApi';

/**
 * - `insecure`: the page is not served over HTTPS, so the browser offers no push at all.
 * - `unsupported`: the browser has no Web Push (on iOS, only a page added to the Home Screen does).
 * - `blocked`: the user denied notifications for this site.
 * - `off` / `on`: whether this browser is subscribed.
 */
export type PushState = 'insecure' | 'unsupported' | 'blocked' | 'off' | 'on';

/** The browser APIs push needs, behind an interface so the logic can be tested without them. */
export interface PushBrowser {
    readonly secure: boolean;
    readonly supported: boolean;

    permission(): NotificationPermission;

    requestPermission(): Promise<NotificationPermission>;

    /** The service worker's registration once it is active; subscribing needs an active one. */
    registration(): Promise<Pick<ServiceWorkerRegistration, 'pushManager'>>;
}

export const SERVICE_WORKER_URL = '/sw.js';

/** The real browser. */
export function browserPush(): PushBrowser {
    const supported = 'serviceWorker' in navigator && 'PushManager' in globalThis && 'Notification' in globalThis;
    return {
        secure: globalThis.isSecureContext,
        supported,
        permission: () => Notification.permission,
        requestPermission: () => Notification.requestPermission(),
        registration: async () => {
            await navigator.serviceWorker.register(SERVICE_WORKER_URL);
            return navigator.serviceWorker.ready;
        },
    };
}

/** Decodes a base64url string, as VAPID keys are sent, into the bytes `subscribe` takes. */
export function base64UrlBytes(value: string): Uint8Array<ArrayBuffer> {
    const base64 = value.replaceAll('-', '+').replaceAll('_', '/').padEnd(Math.ceil(value.length / 4) * 4, '=');
    const binary = atob(base64);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) bytes[i] = binary.codePointAt(i) ?? 0;
    return bytes;
}

export class DevicePush {
    constructor(private readonly api: PushApi, private readonly browser: PushBrowser) {
    }

    async state(): Promise<PushState> {
        const unavailable = this.unavailable();
        if (unavailable) return unavailable;
        const registration = await this.browser.registration();
        return await registration.pushManager.getSubscription() ? 'on' : 'off';
    }

    /**
     * Asks for permission if needed, subscribes and registers the subscription with the server.
     * Resolves to the state afterwards: `blocked` if the user said no.
     */
    async enable(): Promise<PushState> {
        const unavailable = this.unavailable();
        if (unavailable) return unavailable;
        if (this.browser.permission() !== 'granted' && await this.browser.requestPermission() !== 'granted') {
            return this.browser.permission() === 'denied' ? 'blocked' : 'off';
        }
        const registration = await this.browser.registration();
        const existing = await registration.pushManager.getSubscription();
        const subscription = existing ?? await registration.pushManager.subscribe({
            userVisibleOnly: true,
            applicationServerKey: base64UrlBytes(await this.api.publicKey()),
        });
        try {
            await this.api.subscribe(subscription.toJSON());
        } catch (cause) {
            // The server does not know it, so it would never be used: do not leave it behind.
            await subscription.unsubscribe();
            throw cause;
        }
        return 'on';
    }

    /** Stops notifications to this browser, on the server and in the browser. */
    async disable(): Promise<PushState> {
        const registration = await this.browser.registration();
        const subscription = await registration.pushManager.getSubscription();
        if (!subscription) return 'off';
        await this.api.unsubscribe(subscription.endpoint);
        await subscription.unsubscribe();
        return 'off';
    }

    private unavailable(): PushState | null {
        if (!this.browser.secure) return 'insecure';
        if (!this.browser.supported) return 'unsupported';
        if (this.browser.permission() === 'denied') return 'blocked';
        return null;
    }
}
