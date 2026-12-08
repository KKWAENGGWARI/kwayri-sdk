import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

// Runs in a child process so the react-native resolver hook does not leak into other test files.
test('React Native components (react-test-renderer)', () => {
  const run = spawnSync(process.execPath, ['--import', './test/native-hooks.mjs', '--test', 'test/native/components.mjs'], {
    cwd: fileURLToPath(new URL('..', import.meta.url)), encoding: 'utf8',
  });
  assert.equal(run.status, 0, run.stdout + run.stderr);
});
