/**
 * Entry point of the redesigned web UI: wires the router and the state store together and
 * registers the custom elements. Everything visible is rendered by `<ab-app>`.
 */
import {AppShell} from './components/AppShell';
import {APP_BASE, DEFAULT_PATH, ROUTES, setAppContext} from './context';
import {Router} from './router';
import {AppStore} from './store';
import {MoreView} from './views/MoreView';
import {ActivityView, ChangesView, ChatView, HistoryView, NotFoundView} from './views/PlaceholderViews';

const router = new Router(APP_BASE, ROUTES, DEFAULT_PATH);
const store = new AppStore({
    fetch: url => fetch(url),
    openEvents: url => new EventSource(url),
    onUnauthorized: () => location.assign('/pair'),
});
setAppContext({router, store});

customElements.define('ab-chat-view', ChatView);
customElements.define('ab-changes-view', ChangesView);
customElements.define('ab-activity-view', ActivityView);
customElements.define('ab-history-view', HistoryView);
customElements.define('ab-more-view', MoreView);
customElements.define('ab-not-found-view', NotFoundView);

router.start();
// Defined last: the shell renders the current route as soon as it upgrades.
customElements.define('ab-app', AppShell);
void store.connect();
