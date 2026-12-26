import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {noticeFor, pushKind} from '../chat-ui/src/app/push/notification.ts';
import {PushApi} from '../chat-ui/src/app/push/PushApi.ts';
import {base64UrlBytes, DevicePush} from '../chat-ui/src/app/push/DevicePush.ts';
import {NotificationsCard, notificationsCopy} from '../chat-ui/src/app/settings/NotificationsCard.ts';

function jsonResponse(status, body = {}) {
    return {status, ok: status >= 200 && status < 300, json: async () => body};
}

/** A browser whose push subscription is kept in memory. */
function fakeBrowser({secure = true, supported = true, permission = 'default', grant = 'granted'} = {}) {
    let subscription = null;
    const browser = {
        secure,
        supported,
        permissionValue: permission,
        permission: () => browser.permissionValue,
        requestPermission: vi.fn(async () => {
            browser.permissionValue = grant;
            return grant;
        }),
        subscribeOptions: null,
        registration: async () => ({
            pushManager: {
                getSubscription: async () => subscription,
                subscribe: async options => {
                    browser.subscribeOptions = options;
                    subscription = {
                        endpoint: 'https://push.example.com/abc',
                        toJSON: () => ({endpoint: 'https://push.example.com/abc', keys: {p256dh: 'k', auth: 'a'}}),
                        unsubscribe: vi.fn(async () => {
                            subscription = null;
                            return true;
                        }),
                    };
                    return subscription;
                },
            },
        }),
        current: () => subscription,
    };
    return browser;
}

function fakeApi() {
    return {
        publicKey: vi.fn().mockResolvedValue('AQID'),
        subscribe: vi.fn().mockResolvedValue(undefined),
        unsubscribe: vi.fn().mockResolvedValue(undefined),
    };
}

beforeEach(() => vi.spyOn(console, 'error').mockImplementation(() => {
}));
afterEach(() => vi.restoreAllMocks());

describe('push notification text', () => {
    it('reads only the kinds it knows', () => {
        expect(pushKind({kind: 'question'})).toBe('question');
        expect(pushKind({kind: 'toString'})).toBeNull();
        expect(pushKind({kind: 7})).toBeNull();
        expect(pushKind(null)).toBeNull();
        expect(pushKind('done')).toBeNull();
    });

    it('names the project and opens the page that answers it', () => {
        expect(noticeFor('review', 'shop')).toEqual({
            title: 'shop: Review needed', body: 'Agent edits wait for your review.', url: '/app/changes',
            tag: 'agentbridge',
        });
        expect(noticeFor('permission', '').title).toBe('Permission needed');
        expect(noticeFor('question', 'shop').url).toBe('/app/chat');
    });

    it('still says something for a kind from a newer server', () => {
        expect(noticeFor(null, 'shop')).toMatchObject({title: 'shop: AgentBridge', url: '/app/chat'});
    });
});

describe('PushApi', () => {
    it('reads the key and posts subscriptions', async () => {
        const fetch = vi.fn()
            .mockResolvedValueOnce(jsonResponse(200, {publicKey: 'BKey'}))
            .mockResolvedValue(jsonResponse(204));
        const api = new PushApi({fetch, onUnauthorized: vi.fn()});
        expect(await api.publicKey()).toBe('BKey');
        await api.subscribe({endpoint: 'https://e', keys: {p256dh: 'k', auth: 'a'}});
        await api.unsubscribe('https://e');
        expect(fetch.mock.calls.map(([url]) => url))
            .toEqual(['/api/v1/push', '/api/v1/push/subscribe', '/api/v1/push/unsubscribe']);
        expect(JSON.parse(fetch.mock.calls[2][1].body)).toEqual({endpoint: 'https://e'});
    });

    it('refuses an answer without a key, and sends an unpaired device to pairing', async () => {
        await expect(new PushApi({fetch: vi.fn().mockResolvedValue(jsonResponse(200, {})), onUnauthorized: vi.fn()})
            .publicKey()).rejects.toThrow(/without a publicKey/);
        const onUnauthorized = vi.fn();
        await expect(new PushApi({fetch: vi.fn().mockResolvedValue(jsonResponse(401)), onUnauthorized})
            .publicKey()).rejects.toThrow(/no longer paired/);
        expect(onUnauthorized).toHaveBeenCalled();
    });
});

describe('DevicePush', () => {
    it('decodes base64url keys', () => {
        expect(Array.from(base64UrlBytes('AQID'))).toEqual([1, 2, 3]);
        expect(Array.from(base64UrlBytes('-_8'))).toEqual([251, 255]);
    });

    it('says why push is unavailable, insecure first', async () => {
        expect(await new DevicePush(fakeApi(), fakeBrowser({
            secure: false,
            supported: false
        })).state()).toBe('insecure');
        expect(await new DevicePush(fakeApi(), fakeBrowser({supported: false})).state()).toBe('unsupported');
        expect(await new DevicePush(fakeApi(), fakeBrowser({permission: 'denied'})).state()).toBe('blocked');
        expect(await new DevicePush(fakeApi(), fakeBrowser()).state()).toBe('off');
    });

    it('asks for permission, subscribes with the server key and registers the subscription', async () => {
        const api = fakeApi();
        const browser = fakeBrowser();
        const push = new DevicePush(api, browser);
        expect(await push.enable()).toBe('on');
        expect(browser.requestPermission).toHaveBeenCalled();
        expect(browser.subscribeOptions.userVisibleOnly).toBe(true);
        expect(Array.from(browser.subscribeOptions.applicationServerKey)).toEqual([1, 2, 3]);
        expect(api.subscribe).toHaveBeenCalledWith({
            endpoint: 'https://push.example.com/abc',
            keys: {p256dh: 'k', auth: 'a'}
        });
        expect(await push.state()).toBe('on');
    });

    it('stays off when the user declines, and blocked when they block', async () => {
        const dismissed = fakeBrowser({grant: 'default'});
        expect(await new DevicePush(fakeApi(), dismissed).enable()).toBe('off');
        const blocked = fakeBrowser({grant: 'denied'});
        expect(await new DevicePush(fakeApi(), blocked).enable()).toBe('blocked');
    });

    it('drops the browser subscription when the server did not take it', async () => {
        const api = fakeApi();
        api.subscribe.mockRejectedValue(new Error('HTTP 500'));
        const browser = fakeBrowser({permission: 'granted'});
        await expect(new DevicePush(api, browser).enable()).rejects.toThrow('HTTP 500');
        expect(browser.current()).toBeNull();
    });

    it('turning off forgets the subscription on the server and in the browser', async () => {
        const api = fakeApi();
        const browser = fakeBrowser({permission: 'granted'});
        const push = new DevicePush(api, browser);
        await push.enable();
        await push.disable();
        expect(api.unsubscribe).toHaveBeenCalledWith('https://push.example.com/abc');
        expect(browser.current()).toBeNull();
        expect(await push.state()).toBe('off');
        // Already off: nothing to forget.
        await push.disable();
        expect(api.unsubscribe).toHaveBeenCalledTimes(1);
    });
});

describe('NotificationsCard', () => {
    it('offers a button only when the user can act on it here', () => {
        expect(notificationsCopy('insecure').button).toBeNull();
        expect(notificationsCopy('unsupported').button).toBeNull();
        expect(notificationsCopy('blocked').button).toBeNull();
        expect(notificationsCopy('off').button).toBe('Turn on notifications');
        expect(notificationsCopy('on').button).toBe('Turn off notifications');
        expect(notificationsCopy('insecure').text).toMatch(/HTTPS/);
    });

    it('turns notifications on and off with its button', async () => {
        const push = {
            state: vi.fn().mockResolvedValue('off'),
            enable: vi.fn().mockResolvedValue('on'),
            disable: vi.fn().mockResolvedValue('off'),
        };
        const card = new NotificationsCard(push);
        await card.refresh();
        const button = card.element.querySelector('button');
        expect(button.textContent).toBe('Turn on notifications');
        button.click();
        await vi.waitFor(() => expect(button.textContent).toBe('Turn off notifications'));
        button.click();
        await vi.waitFor(() => expect(push.disable).toHaveBeenCalled());
        await vi.waitFor(() => expect(button.textContent).toBe('Turn on notifications'));
    });

    it('says so when turning on fails, and keeps the button', async () => {
        const push = {
            state: vi.fn().mockResolvedValue('off'),
            enable: vi.fn().mockRejectedValue(new Error('offline')),
            disable: vi.fn(),
        };
        const card = new NotificationsCard(push);
        await card.refresh();
        card.element.querySelector('button').click();
        const error = card.element.querySelector('[role="alert"]');
        await vi.waitFor(() => expect(error.hidden).toBe(false));
        expect(error.textContent).toMatch(/Could not turn on notifications/);
        expect(card.element.querySelector('button').disabled).toBe(false);
    });

    it('hides the button where push cannot work', async () => {
        const card = new NotificationsCard({state: vi.fn().mockResolvedValue('insecure')});
        await card.refresh();
        expect(card.element.querySelector('button').hidden).toBe(true);
        expect(card.element.querySelector('p').textContent).toMatch(/HTTPS/);
    });
});
