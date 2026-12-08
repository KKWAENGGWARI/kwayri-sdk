// Recurrence guard (R39): web, node and react-native entry points expose the exact same public exports as index.d.ts.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('..', import.meta.url));
const require = createRequire(import.meta.url);

function dtsValueExports(file) {
  const text = readFileSync(file, 'utf8');
  const names = new Set();
  for (const m of text.matchAll(/^export\s+(?:declare\s+)?(?:function|const|let|var|class)\s+([A-Za-z_$][\w$]*)/gm)) {
    names.add(m[1]);
  }
  return [...names].sort();
}

test('web, node, react-native and CJS entries export the same public API as dist/index.d.ts', async () => {
  const web = Object.keys(await import('../dist/web.js')).sort();
  const node = Object.keys(await import('../dist/node.js')).sort();
  const webCjs = Object.keys(require('../dist/web.cjs')).sort();
  const nodeCjs = Object.keys(require('../dist/node.cjs')).sort();

  const run = spawnSync(
    process.execPath,
    ['--import', './test/native-hooks.mjs', '-e', 'import("./dist/native.js").then((m) => process.stdout.write(JSON.stringify(Object.keys(m).sort())))'],
    { cwd: root, encoding: 'utf8' },
  );
  assert.equal(run.status, 0, run.stderr);
  const native = JSON.parse(run.stdout);
  const declared = dtsValueExports(new URL('../dist/index.d.ts', import.meta.url));

  assert.deepEqual(web, node);
  assert.deepEqual(native, node);
  assert.deepEqual(webCjs, node);
  assert.deepEqual(nodeCjs, node);
  assert.deepEqual(declared, node);
  assert.ok(web.includes('decodeMedia') && web.includes('mediaUrl'));
  assert.ok(native.includes('decodeMedia') && native.includes('mediaUrl'));
});
