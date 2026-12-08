// Minified + gzip size of each entry, as an app bundler would ship it. Budgets: docs/DESIGN.md §4.
import { gzipSync } from 'node:zlib';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import * as esbuild from 'esbuild';

const root = fileURLToPath(new URL('../', import.meta.url));
const external = ['react', 'react-native', '@kwayri/stickers', '@react-native-async-storage/async-storage', './picker-dom.js', './telemetry.js', './query.js', './variant-data.js'];
const entries = [
  ['@kwayri/stickers (core)', 'dist/web.js', 8.5 * 1024],
  ['  + telemetry (on demand)', 'dist/telemetry.js', null],
  ['  + search ranking (on demand)', 'dist/query.js', null],
  ['  + variant data (on demand)', 'dist/variant-data.js', null],
  ['@kwayri/stickers/react', 'dist/react.js', 6 * 1024],
  ['  + pickers (loaded on demand)', 'dist/picker-dom.js', null],
  ['@kwayri/stickers/react-native', 'dist/react-native.js', null],
  ['@kwayri/stickers/element', 'dist/element.js', null],
  ['kwayri.js (CDN, everything)', 'dist/kwayri.js', 26 * 1024],
];
let failed = false;
for (const [name, file, budget] of entries) {
  // An on-demand file shares its common code with the core through chunk-*.js (build.mjs): count only its own bytes.
  const onDemand = name.startsWith('  +') && file.startsWith('dist/') && !file.includes('picker-dom');
  const result = await esbuild.build({ entryPoints: [path.join(root, file)], bundle: true, minify: true, write: false, format: 'esm', platform: 'neutral', external: onDemand ? [...external, './chunk-*'] : external, logLevel: 'silent' });
  const raw = file.endsWith('kwayri.js') ? await readFile(path.join(root, file)) : result.outputFiles[0].contents;
  const gz = gzipSync(raw, { level: 9 }).length;
  const over = budget && gz > budget;
  failed ||= over;
  console.log(`${name.padEnd(30)} ${(raw.length / 1024).toFixed(1).padStart(6)} KB min  ${(gz / 1024).toFixed(2).padStart(6)} KB gzip${budget ? `  (budget ${budget / 1024} KB = ${budget} B, now ${gz} B${over ? ' — OVER' : ''})` : ''}`);
}
if (failed) process.exitCode = 1;
