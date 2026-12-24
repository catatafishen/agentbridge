/**
 * The connected agent's session options, as `GET /api/v1/settings/options` sends them
 * (WebSettingsRoutes.java).
 */
import type {Choice} from '../store';

export const SETTINGS_PATH = '/settings';
export const OPTIONS_URL = '/api/v1/settings/options';

export interface OptionValue {
    readonly id: string;
    readonly label: string;
}

export interface SessionOption {
    readonly key: string;
    readonly label: string;
    /** The value in effect; empty is the agent's default. */
    readonly current: string;
    readonly values: readonly OptionValue[];
}

function parseValue(value: unknown): OptionValue {
    const v = value as Partial<Record<keyof OptionValue, unknown>> | null;
    if (!v || typeof v.id !== 'string' || typeof v.label !== 'string') {
        throw new TypeError('Malformed option value: ' + JSON.stringify(value));
    }
    return {id: v.id, label: v.label};
}

function parseOption(value: unknown): SessionOption {
    const v = value as Partial<Record<keyof SessionOption, unknown>> | null;
    if (!v || typeof v.key !== 'string' || typeof v.label !== 'string' || typeof v.current !== 'string'
        || !Array.isArray(v.values)) {
        throw new TypeError('Malformed session option: ' + JSON.stringify(value));
    }
    return {key: v.key, label: v.label, current: v.current, values: v.values.map(parseValue)};
}

export function parseOptions(body: unknown): SessionOption[] {
    const options = (body as { options?: unknown } | null)?.options;
    if (!Array.isArray(options)) throw new TypeError('Malformed session options: ' + JSON.stringify(body));
    return options.map(parseOption);
}

/**
 * What the agent card says about the connection: which agent, and on which model when the agent
 * reported one.
 */
export function connectionSummary(agent: string, modelId: string, models: readonly Choice[]): string {
    const modelName = models.find(candidate => candidate.id === modelId)?.name ?? modelId;
    const who = agent || 'An agent';
    return modelName ? `${who} is connected, using ${modelName}.` : `${who} is connected.`;
}
