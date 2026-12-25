/**
 * A question the agent asked with the plugin's `prompt_user` tool, as the IDE's chat shows it:
 * the question in the agent's bubble and the answer in the user's. The IDE draws those bubbles
 * itself and keeps only the tool call in the conversation, so the web Chat reads them back from
 * the call's input and output (PromptUserTool.java).
 */
import type {ChatEntry} from './model';

export const PROMPT_USER_TOOL = 'prompt_user';
/** How PromptUserTool starts the result when no answer came (timed out, cancelled, superseded). */
const ERROR_PREFIX = 'Error: ';

export interface AskedQuestion {
    readonly question: string;
    /** What the user answered; null when no answer came. */
    readonly answer: string | null;
    /** Why no answer came, such as "user response timed out"; null when there is an answer. */
    readonly problem: string | null;
}

/**
 * The question and answer of a finished `prompt_user` call that waited for the answer; null for
 * any other entry. These stay tool chips:
 * - a call still waiting, as the pending card above the message box shows the question then;
 * - `wait: false`, whose buttons answer later with a prompt of their own;
 * - a call whose input was cut short and cannot be read.
 */
export function askedQuestion(entry: ChatEntry): AskedQuestion | null {
    if (entry.type !== 'tool' || entry.tool !== PROMPT_USER_TOOL || entry.argumentsTruncated) return null;
    if (entry.status === 'running' || entry.status === 'pending') return null;
    const result = entry.result ?? null;
    if (result === null) return null;
    const input = parseObject(entry.arguments);
    const question = input?.question;
    if (typeof question !== 'string' || question.trim() === '' || input?.wait === false) return null;
    if (result.startsWith(ERROR_PREFIX)) {
        return {question, answer: null, problem: result.slice(ERROR_PREFIX.length)};
    }
    return {question, answer: result, problem: null};
}

function parseObject(json: string | null | undefined): Record<string, unknown> | null {
    if (!json) return null;
    try {
        const value: unknown = JSON.parse(json);
        return value !== null && typeof value === 'object' && !Array.isArray(value)
            ? value as Record<string, unknown>
            : null;
    } catch {
        // Not JSON: drawn as an ordinary tool chip.
        return null;
    }
}
