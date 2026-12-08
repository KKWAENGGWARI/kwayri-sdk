// Red team round 3 (R3-03…R3-07): regressions from the round-2 language views and the
// on-demand code (each reproduced by the red team on the round-2 code).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { createKwayri } from '@kwayri/stickers';
import { clientForLang, clientWith } from '../src/client-lang.js';
import { FIXTURES, ORIGIN, fixtureFetch, memoryStorage } from './helpers.mjs';

const version = JSON.parse(readFileSync(FIXTURES + 'data/version.json', 'utf8'));
const DAY = 24 * 3600e3;
const h16 = (text) => createHash('sha256').update(text).digest('hex').slice(0, 16);
const make = (storage, state, options = {}) => createKwayri({ lang: 'en', origin: ORIGIN, cache: { storage }, fetch: fixtureFetch(state), ...options });
const langKeys = (storage) => [...storage.map.keys()].filter((k) => k.includes('kw2:lang:')).map((k) => k.split('kw2:')[1]).sort();

/** A new catalog where the `lang` file changed, so a daily check would have to fetch it again. */
function changed(lang) {
  const file = JSON.parse(readFileSync(FIXTURES + `data/l/${lang}.${version.langs[lang]}.json`, 'utf8'));
  const first = Object.keys(file.stickers)[0];
  file.stickers[first] = ['changed', ...file.stickers[first].slice(1)];
  const text = JSON.stringify(file);
  const path = `/data/l/${lang}.${h16(text)}.json`;
  return { next: { ...version, langs: { ...version.langs, [lang]: h16(text) } }, text, path };
}

test('R3-05: a language view that only draws never downloads its language file at the daily check', async () => {
  const storage = memoryStorage();
  let now = 1_000_000;
  const state = {};
  const app = make(storage, state, { now: () => now });
  await app.stickers.collections();
  const ja = clientForLang(app, 'ja');
  await ja.draw('aengkol-01-01');
  assert.ok(!state.log.some((p) => p.startsWith('/data/l/ja')), 'drawing reads no language file');
  const { next, text, path } = changed('ja');
  state.overrides = { '/data/version.json': JSON.stringify(next), [path]: text };
  state.log.length = 0;
  now += DAY * 2;
  assert.equal(await app.refresh(), true);
  assert.deepEqual(state.log, ['/data/version.json'], 'no Japanese file for a view that only draws');
  assert.deepEqual(langKeys(storage), ['lang:en']);
  app.close();
});

test('R3-05: a closed language view leaves the daily check and its language file leaves the device', async () => {
  const storage = memoryStorage();
  let now = 1_000_000;
  const state = {};
  const app = make(storage, state, { now: () => now });
  await app.stickers.search('love');
  const ko = clientForLang(app, 'ko');
  await ko.stickers.search('사랑');
  assert.deepEqual(langKeys(storage), ['lang:en', 'lang:ko']);
  ko.close();
  const { next, text, path } = changed('ko');
  state.overrides = { '/data/version.json': JSON.stringify(next), [path]: text };
  state.log.length = 0;
  now += DAY * 2;
  assert.equal(await app.refresh(), true);
  assert.deepEqual(state.log, ['/data/version.json'], 'the closed view does not fetch its new Korean file');
  assert.deepEqual(langKeys(storage), ['lang:en'], 'and its old one is removed');
  app.close();
});

function recorder() {
  const calls = [];
  const res = (body, status = 200) => new Response(body == null ? null : JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
  return {
    calls,
    fetch: async (url, init = {}) => {
      calls.push({ url: String(url), body: init.body ? JSON.parse(init.body) : null });
      if (String(url).endsWith('/tickets')) return res({ v: 1, ticket: 'tk', exp: Date.now() + 3600e3 });
      return res(null, 204);
    },
  };
}

test('R3-06: a view created with telemetry: false (data-telemetry="off") sends nothing even when the app client does', async () => {
  const rec = recorder();
  const app = createKwayri({ lang: 'en', origin: ORIGIN, cache: false, fetch: fixtureFetch({}), telemetry: { enabled: true, fetch: rec.fetch } });
  assert.ok(app.telemetry);
  const off = clientWith(app, { telemetry: false });
  assert.equal(off.telemetry, null);
  assert.equal(off.signal('pick', { stickerId: 'aengkol-01-01', packId: 'aengkol-01', variantId: 0 }), false);
  await app.telemetry.flush();
  assert.equal(rec.calls.length, 0, 'no popularity request');
  app.close();
});

test('R3-07: a signal from a language view is counted in that view\'s language', async () => {
  const rec = recorder();
  const app = createKwayri({ lang: 'en', origin: ORIGIN, cache: false, fetch: fixtureFetch({}), telemetry: { enabled: true, fetch: rec.fetch, project: 'demo' } });
  const ko = clientForLang(app, 'ko');
  assert.equal(ko.telemetry, app.telemetry, 'still one sender');
  assert.equal(ko.signal('pick', { stickerId: 'aengkol-01-01' }), true);
  assert.equal(app.signal('pick', { stickerId: 'aengkol-01-02' }), true);
  assert.equal(await app.telemetry.flush(), true);
  const rows = rec.calls.filter((c) => c.url.endsWith('/batches')).flatMap((c) => c.body.rows);
  assert.deepEqual(rows.map((r) => [r[0], r[3]]).sort(), [['aengkol-01-01', 'ko'], ['aengkol-01-02', 'en']]);
  app.close();
});

test('R3-04: a catalog without a variant index answers variants() with [] and variant() with null', async () => {
  const { variants, ...noVariants } = version;
  assert.ok(variants, 'the fixture has a variant index to remove');
  const kw = make(memoryStorage(), { overrides: { '/data/version.json': JSON.stringify(noVariants) } });
  assert.deepEqual(await kw.stickers.variants('aengkol-01-01'), []);
  assert.equal(await kw.stickers.variant('aengkol-01-01', 'v1'), null);
  assert.equal(await kw.stickers.resolveVariant('aengkol-01-01'), null);
  kw.close();
});
