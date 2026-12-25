/**
 * Entry point of the redesigned web UI: wires the router and the state stores together and
 * registers the custom elements. Everything visible is rendered by `<ab-app>`.
 */
import {ActivityStore} from './activity/ActivityStore';
import {loadAppearance} from './appearance';
import {ChatStore} from './chat/ChatStore';
import {AppShell} from './components/AppShell';
import {APP_BASE, DEFAULT_PATH, ROUTES, setAppContext} from './context';
import {HistoryApi} from './history/HistoryApi';
import {browserPush, DevicePush, SERVICE_WORKER_URL} from './push/DevicePush';
import {PushApi} from './push/PushApi';
import {ReviewStore} from './review/ReviewStore';
import {Router} from './router';
import {SettingsApi} from './settings/SettingsApi';
import {AppStore} from './store';
import {ActivityView} from './views/ActivityView';
import {ChangesView} from './views/ChangesView';
import {ChatView} from './views/ChatView';
import {HistoryView} from './views/HistoryView';
import {NotFoundView} from './views/NotFoundView';
import {SettingsView} from './views/SettingsView';

const onUnauthorized = () => location.assign('/pair');
const router = new Router(APP_BASE, ROUTES, DEFAULT_PATH);
const store = new AppStore({
    fetch: url => fetch(url),
    openEvents: url => new EventSource(url),
    onUnauthorized,
});
// Created before the store connects, so they load their snapshots with the first one.
const chat = new ChatStore({fetch: url => fetch(url), events: store, onUnauthorized});
const review = new ReviewStore({fetch: url => fetch(url), events: store, onUnauthorized});
const activity = new ActivityStore({fetch: url => fetch(url), events: store, onUnauthorized});
const historyApi = new HistoryApi({fetch: url => fetch(url), onUnauthorized});
const settings = new SettingsApi({fetch: (url, init) => fetch(url, init), onUnauthorized});
const browser = browserPush();
const push = new DevicePush(new PushApi({fetch: (url, init) => fetch(url, init), onUnauthorized}), browser);
setAppContext({router, store, chat, review, activity, history: historyApi, settings, push});

customElements.define('ab-chat-view', ChatView);
customElements.define('ab-changes-view', ChangesView);
customElements.define('ab-activity-view', ActivityView);
customElements.define('ab-history-view', HistoryView);
customElements.define('ab-settings-view', SettingsView);
customElements.define('ab-not-found-view', NotFoundView);

router.start();
// Defined last: the shell renders the current route as soon as it upgrades.
customElements.define('ab-app', AppShell);
void store.connect();
const appearance = {fetch: (url: string) => fetch(url)};
void loadAppearance(appearance);
document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') void loadAppearance(appearance);
});
// The service worker shows notifications and an explanation when the IDE cannot be reached. It
// is registered once the page has loaded, so it does not compete with it.
if (browser.secure && 'serviceWorker' in navigator) {
    addEventListener('load', () => {
        navigator.serviceWorker.register(SERVICE_WORKER_URL)
            .catch((cause: unknown) => console.warn('[AgentBridge] service worker not registered', cause));
    });
}
