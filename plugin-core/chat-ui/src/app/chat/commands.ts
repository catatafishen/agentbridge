/**
 * The slash commands the composer completes, as `GET /api/v1/chat/commands` sends them
 * (WebCommandRoutes.java): the plugin's own, then the connected agent's.
 */
import {getJson, type GetJsonDeps} from '../http';

export const COMMANDS_URL = '/api/v1/chat/commands';

export interface SlashCommand {
    /** With its leading `/`. */
    readonly name: string;
    readonly description: string;
}

export function parseCommands(body: Record<string, unknown>): SlashCommand[] {
    if (!Array.isArray(body.commands)) throw new TypeError('Commands response has no command list');
    return body.commands.map((item: unknown) => {
        const command = item as Record<string, unknown> | null;
        if (typeof command?.name !== 'string' || typeof command.description !== 'string') {
            throw new TypeError('Bad slash command');
        }
        return {name: command.name, description: command.description};
    });
}

/**
 * Whether `text` is a command being typed: a `/` then the start of a name, on one line. As soon as
 * a space follows the name the user is writing its arguments, and completion has nothing to add.
 */
export function isCommandPrefix(text: string): boolean {
    return /^\/\S*$/.test(text);
}

/** The commands whose names start with what was typed, case-insensitively, as the IDE matches them. */
export function matchCommands(text: string, commands: readonly SlashCommand[]): SlashCommand[] {
    if (!isCommandPrefix(text)) return [];
    const typed = text.toLowerCase();
    return commands.filter(command => command.name.toLowerCase().startsWith(typed));
}

/** Reads the commands on offer; none while no agent runs or when the device is no longer paired. */
export class CommandApi {
    constructor(private readonly deps: GetJsonDeps = {
        fetch: url => fetch(url),
        onUnauthorized: () => location.assign('/pair'),
    }) {
    }

    async list(): Promise<SlashCommand[]> {
        const body = await getJson(this.deps, COMMANDS_URL);
        return body === null ? [] : parseCommands(body);
    }
}
