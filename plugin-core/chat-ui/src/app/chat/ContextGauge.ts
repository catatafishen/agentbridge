import {el} from '../dom';
import type {ContextUsage} from '../store';
import {formatCount} from './renderEntry';

/** Above these shares of the window the meter turns to warning and then to danger. */
const WARN_AT = 0.6;
const FULL_AT = 0.85;

/**
 * How full the context window is, as the IDE's stats line says it: `46k / 200k (23%)`. A
 * conversation over the window shows the real percentage, not a capped one, so it is visible that
 * the next request is likely to be trimmed or rejected.
 */
export function contextText(usage: ContextUsage): string {
    const percent = Math.round(usage.used * 100 / usage.size);
    return `${formatCount(usage.used)} / ${formatCount(usage.size)} (${percent}%)`;
}

/** The chat's context window as a meter with its figures; hidden until the agent reports them. */
export class ContextGauge {
    private readonly meter = el('meter', {
        id: 'chat-context', class: 'context-meter', min: '0', max: '1',
        low: String(WARN_AT), high: String(FULL_AT), optimum: '0',
    });
    private readonly text = el('span', {class: 'context-text'});
    readonly element = el('div', {class: 'context-gauge'},
        el('label', {for: 'chat-context'}, 'Context'), this.meter, this.text);

    update(usage: ContextUsage | null): void {
        this.element.hidden = usage === null;
        if (usage === null) return;
        const text = contextText(usage);
        // The meter's own range stops at full; the text keeps the real figure.
        this.meter.value = Math.min(1, usage.used / usage.size);
        this.meter.setAttribute('aria-valuetext', text);
        this.text.textContent = text;
    }
}
