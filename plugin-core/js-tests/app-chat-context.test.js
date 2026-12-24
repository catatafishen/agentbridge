import {describe, expect, it} from 'vitest';
import {ContextGauge, contextText} from '../chat-ui/src/app/chat/ContextGauge.ts';

describe('contextText', () => {
    it('says how much of the window is used, as the IDE stats line does', () => {
        expect(contextText({used: 46_000, size: 200_000})).toBe('46k / 200k (23%)');
        expect(contextText({used: 900, size: 8_000})).toBe('900 / 8.0k (11%)');
    });

    it('shows the real percentage of a conversation over the window', () => {
        expect(contextText({used: 210_000, size: 200_000})).toBe('210k / 200k (105%)');
    });
});

describe('ContextGauge', () => {
    it('is hidden until the agent reports the window', () => {
        const gauge = new ContextGauge();
        gauge.update(null);
        expect(gauge.element.hidden).toBe(true);
    });

    it('fills the meter up to full and keeps the real figure in its text', () => {
        const gauge = new ContextGauge();
        gauge.update({used: 210_000, size: 200_000});
        const meter = gauge.element.querySelector('meter');
        expect(gauge.element.hidden).toBe(false);
        expect(meter.value).toBe(1);
        expect(meter.getAttribute('aria-valuetext')).toBe('210k / 200k (105%)');
        expect(gauge.element.querySelector('.context-text').textContent).toBe('210k / 200k (105%)');
    });
});
