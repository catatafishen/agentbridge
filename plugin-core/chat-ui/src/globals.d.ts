/**
 * Ambient type declarations for globals shared between bundles.
 *
 * chat-components.js (from index.ts) exposes ChatController on globalThis, and the IDE's chat
 * panel calls it and installs {@link WebBridge} as window._bridge. This file types that link.
 */

import type ChatControllerType from './ChatController';
import type ToolCallsControllerType from './ToolCallsController';

/** The calls the chat components make back into the IDE. */
export interface WebBridge {
    openFile(href: string): void;

    openUrl(href: string): void;

    setCursor(cursor: string): void;

    loadMore(): Promise<Response>;

    quickReply(text: string): Promise<Response>;

    permissionResponse(data: string): void;

    openPermissionDiff(reqId: string, path: string, oldText: string, newText: string): void;

    openScratch(): void;

    showToolPopup(): void;

    cancelNudge(id: string): Promise<Response>;

    autoScrollDisabled?(): void;

    autoScrollEnabled?(): void;
}

declare global {
    // eslint-disable-next-line no-var
    var ChatController: typeof ChatControllerType;

    // eslint-disable-next-line no-var
    var ToolCallsController: typeof ToolCallsControllerType;

    interface Window {
        _bridge?: WebBridge;
    }
}

export {};
