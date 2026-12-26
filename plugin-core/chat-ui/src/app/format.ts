/** "1 file", "3 files": a count with its noun in the matching number. */
export function count(n: number, singular: string, plural = singular + 's'): string {
    return `${n} ${n === 1 ? singular : plural}`;
}
