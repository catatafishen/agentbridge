/**
 * The services every view shares, created once in `main.ts`. Views read them from here instead of
 * reaching for globals, and tests replace them with fakes via {@link setAppContext}.
 */
import type {ActivityStore} from './activity/ActivityStore';
import type {ChatStore} from './chat/ChatStore';
import type {HistoryApi} from './history/HistoryApi';
import type {IconName} from './icons';
import type {DevicePush} from './push/DevicePush';
import type {ReviewStore} from './review/ReviewStore';
import {type RouteDefinition, Router} from './router';
import type {SettingsApi} from './settings/SettingsApi';
import type {AppStore} from './store';

export const APP_BASE = '/app';
export const DEFAULT_PATH = '/chat';

export interface NavRoute extends RouteDefinition {
    readonly icon: IconName;
}

/** The five destinations, in navigation order. They are the same at every screen size. */
export const ROUTES: readonly NavRoute[] = [
    {path: '/chat', title: 'Chat', view: 'ab-chat-view', icon: 'chat'},
    {path: '/changes', title: 'Changes', view: 'ab-changes-view', icon: 'changes'},
    {path: '/activity', title: 'Activity', view: 'ab-activity-view', icon: 'activity'},
    {path: '/history', title: 'History', view: 'ab-history-view', icon: 'history'},
    {path: '/settings', title: 'Settings', view: 'ab-settings-view', icon: 'settings'},
];

export interface AppContext {
    readonly router: Router;
    readonly store: AppStore;
    readonly chat: ChatStore;
    readonly review: ReviewStore;
    readonly activity: ActivityStore;
    readonly history: HistoryApi;
    readonly settings: SettingsApi;
    readonly push: DevicePush;
}

let context: AppContext | null = null;

export function setAppContext(value: AppContext): void {
    context = value;
}

export function appContext(): AppContext {
    if (!context) throw new Error('App context used before main.ts initialised it');
    return context;
}
