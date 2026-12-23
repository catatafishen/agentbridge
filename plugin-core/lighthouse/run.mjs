/**
 * Runs Lighthouse against every view in views.json, on mobile and on desktop, and fails when a
 * score drops below its threshold.
 *
 *   npm run lighthouse                 # every view
 *   npm run lighthouse -- chat more    # only the named views
 *
 * Build the UI first (cd ../chat-ui && npm run build): this measures the production bundle,
 * served by the fixture server. Reports are written to ./reports as JSON.
 *
 * Chrome is found by chrome-launcher; set CHROME_PATH to use a specific binary.
 */
import {mkdir, readFile, writeFile} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';
import lighthouse, {desktopConfig} from 'lighthouse';
import * as chromeLauncher from 'chrome-launcher';
import {createFixtureServer} from './fixture-server.mjs';

/**
 * SEO is not measured: the UI is a private tool behind pairing and is marked noindex on purpose.
 * Accessibility and best practices must be perfect; performance has a floor per form factor.
 */
const CATEGORIES = ['performance', 'accessibility', 'best-practices'];
const THRESHOLDS = {
    mobile: {performance: 0.9, accessibility: 1, 'best-practices': 1},
    desktop: {performance: 0.95, accessibility: 1, 'best-practices': 1},
};
const FORM_FACTORS = [
    {name: 'mobile', config: undefined},
    {name: 'desktop', config: desktopConfig},
];
const REPORTS_DIR = fileURLToPath(new URL('./reports/', import.meta.url));

async function loadViews(filter) {
    const views = JSON.parse(await readFile(new URL('./views.json', import.meta.url), 'utf8'));
    if (filter.length === 0) return views;
    const unknown = filter.filter(name => !views.some(view => view.name === name));
    if (unknown.length > 0) {
        throw new Error(`Unknown view(s): ${unknown.join(', ')}. Known: ${views.map(v => v.name).join(', ')}`);
    }
    return views.filter(view => filter.includes(view.name));
}

/** The audits that cost points in a category, for the failure message. */
function failingAudits(lhr, categoryId) {
    return lhr.categories[categoryId].auditRefs
        .filter(ref => ref.weight > 0)
        .map(ref => lhr.audits[ref.id])
        .filter(audit => audit.score !== null && audit.score < 1)
        .map(audit => `${audit.id}: ${audit.title}`);
}

function evaluate(lhr, formFactor) {
    const scores = {};
    const failures = [];
    for (const category of CATEGORIES) {
        const score = lhr.categories[category]?.score;
        if (typeof score !== 'number') {
            failures.push(`${category}: no score (${lhr.runtimeError?.message ?? 'Lighthouse did not report why'})`);
            continue;
        }
        scores[category] = Math.round(score * 100);
        const minimum = THRESHOLDS[formFactor][category];
        if (score < minimum) {
            failures.push(`${category} ${scores[category]} < ${Math.round(minimum * 100)}\n      `
                + failingAudits(lhr, category).join('\n      '));
        }
    }
    return {scores, failures};
}

async function main() {
    const views = await loadViews(process.argv.slice(2));
    await mkdir(REPORTS_DIR, {recursive: true});

    const {server, setFixture} = createFixtureServer();
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    const origin = `http://localhost:${server.address().port}`;
    const chrome = await chromeLauncher.launch({chromeFlags: ['--headless=new', '--no-sandbox']});

    let failed = 0;
    try {
        for (const view of views) {
            setFixture(view.fixture);
            for (const formFactor of FORM_FACTORS) {
                const result = await lighthouse(origin + view.path,
                    {port: chrome.port, output: 'json', logLevel: 'error', onlyCategories: CATEGORIES},
                    formFactor.config);
                await writeFile(`${REPORTS_DIR}${view.name}-${formFactor.name}.json`, result.report);
                const {scores, failures} = evaluate(result.lhr, formFactor.name);
                const summary = CATEGORIES.map(c => `${c} ${scores[c] ?? '–'}`).join('  ');
                console.log(`${failures.length ? '✗' : '✓'} ${view.name.padEnd(12)} ${formFactor.name.padEnd(8)} ${summary}`);
                for (const failure of failures) console.log(`    ${failure}`);
                if (failures.length) failed++;
            }
        }
    } finally {
        await chrome.kill();
        server.closeAllConnections();
        server.close();
    }

    if (failed > 0) {
        console.error(`\n${failed} Lighthouse run(s) below threshold. Reports: ${REPORTS_DIR}`);
        process.exit(1);
    }
    console.log(`\nAll ${views.length * FORM_FACTORS.length} Lighthouse runs passed.`);
}

main().catch(error => {
    console.error(error);
    process.exit(1);
});
