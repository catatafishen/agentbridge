import {el} from '../dom';
import {readPreference, savePreference, type ThemePreference} from '../theme';

const THEME_OPTIONS: ReadonlyArray<{ value: ThemePreference; label: string }> = [
    {value: 'system', label: 'Match device'},
    {value: 'light', label: 'Light'},
    {value: 'dark', label: 'Dark'},
];

/** This device's theme. It is kept in the browser, so each device chooses its own. */
export function appearanceCard(): HTMLElement {
    const current = readPreference();
    const group = el('fieldset', {class: 'choice-group'}, el('legend', {}, 'Theme'));
    for (const option of THEME_OPTIONS) {
        const input = el('input', {type: 'radio', name: 'theme', value: option.value, id: 'theme-' + option.value});
        input.checked = option.value === current;
        input.addEventListener('change', () => savePreference(option.value));
        group.append(el('label', {class: 'choice', for: input.id}, input, el('span', {}, option.label)));
    }
    return el('section', {class: 'card', 'aria-labelledby': 'settings-appearance'},
        el('h2', {id: 'settings-appearance'}, 'Appearance'), group);
}
