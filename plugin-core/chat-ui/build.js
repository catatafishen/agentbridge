import * as esbuild from 'esbuild';
import {copyFile} from 'node:fs/promises';

const banner = `/*
 * ⚠️  AUTO-GENERATED FILE - DO NOT EDIT DIRECTLY!
 *
 * This file is built from TypeScript sources in plugin-core/chat-ui/src/
 *
 * To make changes:
 *   1. Edit the TypeScript files in plugin-core/chat-ui/src/
 *   2. Run: cd plugin-core/chat-ui && npm run build
 *   3. The changes will be compiled into this file
 *
 * See plugin-core/chat-ui/README.md for more information.
 */`;

const sourcemaps = process.env.BUILD_SOURCEMAPS === '1';

async function build() {
    // Use esbuild's banner option so sourcemaps account for banner line offsets.
    const jsBanner = {js: banner};

    // 1. Chat components — custom elements + ChatController (loaded first)
    await esbuild.build({
        entryPoints: ['src/index.ts'],
        bundle: true,
        format: 'iife',
        globalName: '__chatUI',
        outfile: 'dist/chat-components.js',
        target: 'es2022',
        sourcemap: sourcemaps ? 'inline' : false,
        banner: jsBanner,
    });

    // 2. Web app — PWA page logic (loaded after chat-components)
    await esbuild.build({
        entryPoints: ['src/web-app.ts'],
        bundle: true,
        format: 'iife',
        globalName: '__webApp',
        outfile: 'dist/web-app.js',
        target: 'es2022',
        sourcemap: sourcemaps ? 'inline' : false,
        banner: jsBanner,
    });

    // 3. Service worker — runs in SW context, no DOM
    await esbuild.build({
        entryPoints: ['src/sw.ts'],
        bundle: true,
        format: 'iife',
        outfile: 'dist/sw.js',
        target: 'es2022',
        sourcemap: sourcemaps ? 'inline' : false,
        banner: jsBanner,
    });

    // 4. Redesigned web UI (src/app) — app shell, pre-paint theme script and stylesheet.
    //    Minified: this is what the browser downloads and what Lighthouse measures.
    await esbuild.build({
        entryPoints: {
            'app': 'src/app/main.ts',
            'theme-init': 'src/app/theme-init.ts',
        },
        bundle: true,
        format: 'iife',
        outdir: 'dist',
        target: 'es2022',
        minify: !sourcemaps,
        sourcemap: sourcemaps ? 'inline' : false,
        banner: jsBanner,
    });
    await esbuild.build({
        entryPoints: ['src/app/app.css'],
        bundle: true,
        outfile: 'dist/app.css',
        minify: true,
    });
    for (const page of ['app.html', 'pair.html']) {
        await copyFile(`src/app/${page}`, `dist/${page}`);
    }

    console.log('✓ Built: chat-components.js, web-app.js, sw.js, app.js, theme-init.js, app.css, app.html, pair.html');
}

build().catch(error => {
    // esbuild prints its own diagnostics; this covers everything else (e.g. a missing page).
    console.error(error);
    process.exit(1);
});
