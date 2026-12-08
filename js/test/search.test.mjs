import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createKwayri, fold } from '@kwayri/stickers';
import { rank } from '../src/search.js';
import { FIXTURES, ORIGIN, fixtureFetch, memoryStorage } from './helpers.mjs';

// search-cases.json holds the ids stickers.kwayri.ai's own search function returns for each query.
const cases = JSON.parse(readFileSync(FIXTURES + 'search-cases.json', 'utf8'));
const clients = {};
const client = (lang) => (clients[lang] ||= createKwayri({ lang, origin: ORIGIN, watch: false, cache: { storage: memoryStorage() }, fetch: fixtureFetch() }));

for (const { lang, q, ids } of cases) {
  test(`search ${lang} ${JSON.stringify(q)} matches the site`, async () => {
    const found = await client(lang).stickers.search(q, { limit: 1000 });
    assert.deepEqual(found.map((a) => a.id), ids);
  });
}

test('fold ignores case and full-width forms', () => {
  assert.equal(fold('ＹＥＳ'), 'yes');
  assert.equal(fold('Hug'), 'hug');
});

test('limit, offset and an empty query', async () => {
  const kw = client('ko');
  const all = await kw.stickers.search('좋', { limit: 1000 });
  const page = await kw.stickers.search('좋', { limit: 3, offset: 2 });
  assert.deepEqual(page.map((a) => a.id), all.slice(2, 5).map((a) => a.id));
  assert.deepEqual(await kw.stickers.search('   '), []);
});

test('an emotion filters like tapping its chip, and combines with a query', async () => {
  const kw = client('en');
  const version = JSON.parse(readFileSync(FIXTURES + 'data/version.json', 'utf8'));
  const raw = JSON.parse(readFileSync(FIXTURES + `data/l/en.${version.langs.en}.json`, 'utf8')).chips[0];
  const [chip] = await kw.stickers.emotions();
  assert.equal(chip.id, raw.id);
  const byChip = await kw.stickers.search('', { emotion: chip.id, limit: 1000 });
  const byLabel = await kw.stickers.search(raw.q || raw.label, { limit: 1000 });
  assert.ok(byChip.length > 0);
  assert.deepEqual(byChip.map((a) => a.id), byLabel.map((a) => a.id));
  const both = await kw.stickers.search('love', { emotion: chip.id, limit: 1000 });
  for (const a of both) assert.ok(byChip.some((b) => b.id === a.id));
});

test('search results carry the localized title and pack name', async () => {
  const [first] = await client('en').stickers.search('love');
  assert.equal(first.lang, 'en');
  assert.ok(first.title);
  assert.ok(first.collection.name && !/[가-힣]/.test(first.collection.name));
});

test('search strips trailing punctuation, prefers word boundaries, and matches multi-word AND queries', () => {
  const rows = [
    { id: 'p1-01' },
    { id: 'p1-02' },
    { id: 'p1-03' },
  ];
  const words = {
    'p1-01': ['shirt', 'white'],
    'p1-02': ['say hi', 'big hug'],
    'p1-03': ['happy birthday', 'bday', 'congrats'],
  };
  const byId = (q) => rank(rows, q, (r) => words[r.id]).map((r) => r.id);
  // Word boundary ("say hi") ranks above substring ("shirt" / "white")
  assert.deepEqual(byId('hi'), ['p1-02', 'p1-01']);
  // Punctuation stripped ("congrats!" -> "congrats")
  assert.deepEqual(byId('congrats!'), ['p1-03']);
  // Multi-word AND ("happy bday" matches across keywords)
  assert.deepEqual(byId('happy bday'), ['p1-03']);
});
