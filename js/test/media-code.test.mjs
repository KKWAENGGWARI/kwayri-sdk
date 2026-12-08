import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { decodeMedia, mediaUrl } from '../src/media-code.js';
import { FIXTURES } from './helpers.mjs';

// The same table runs in Android, iOS, ais_api and the stickers build (docs/DELIVERY.md §2).
const table = JSON.parse(readFileSync(FIXTURES + 'media-codes.json', 'utf8'));

for (const { owner, code, path } of table.ok) test(`decodes ${path}`, () => assert.equal(decodeMedia(code, owner), path));
for (const { owner, code, why } of table.bad) test(`rejects: ${why}`, () => assert.equal(decodeMedia(code, owner), null));

test('lengths are 8, 12 and 47 characters', () => {
  assert.deepEqual([...new Set(table.ok.map((r) => r.code.length))].sort((a, b) => a - b), [8, 12, 47]);
});

test('mediaUrl builds an absolute address and never throws', () => {
  const [r] = table.ok;
  assert.equal(mediaUrl(r.code, r.owner, 'https://o.test'), `https://o.test/${r.path}`);
  for (const junk of [undefined, null, '', 42, {}, '!!!!!!!!', 'A'.repeat(64)]) assert.equal(mediaUrl(junk, r.owner, 'https://o.test'), null);
  assert.equal(mediaUrl('https://x.test/a.webp', r.owner, 'https://o.test'), 'https://x.test/a.webp');
});
