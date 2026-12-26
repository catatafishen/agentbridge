import {describe, expect, it} from 'vitest';
import {count} from '../chat-ui/src/app/format.ts';

describe('count', () => {
    it('uses the singular only for exactly one', () => {
        expect(count(1, 'file')).toBe('1 file');
        expect(count(0, 'file')).toBe('0 files');
        expect(count(3, 'sub-agent')).toBe('3 sub-agents');
    });

    it('takes an irregular plural', () => {
        expect(count(2, 'match', 'matches')).toBe('2 matches');
    });
});
