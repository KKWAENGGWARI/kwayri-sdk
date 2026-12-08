// Red team round 4 (R4-01, R4-02): a view made from a view keeps its own options at any
// depth (telemetry on/off, language, origin), and a closed view leaves the shared view pool.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { createKwayri } from '@kwayri/stickers';
import { clientForLang, clientWith } from '../src/client-lang.js';
import { FIXTURES, ORIGIN, fixtureFetch, memoryStorage } from './helpers.mjs';

const pick = { stickerId: 'aengkol-01-01', packId: 'aengkol-01', variantId: 0 };

function recorder() {
  const calls = [];
  const res = (body, status = 200) => new Response(body == null ? null : JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
  return {
    calls,
    tickets: () => calls.filter((c) => c.url.endsWith('/tickets')),
    rows: () => calls.filter((c) => c.url.endsWith('/batches')).flatMap((c) => c.body.rows),
    fetch: async (url, init = {}) => {
      calls.push({ url: String(url), body: init.body ? JSON.parse(init.body) : null });
      if (String(url).endsWith('/tickets')) return res({ v: 1, ticket: 'tk', exp: Date.now() + 3600e3 });
      return res(null, 204);
    },
  };
}
const app = (telemetry) => createKwayri({ lang: 'en', origin: ORIGIN, cache: false, fetch: fixtureFetch({}), ...(telemetry ? { telemetry } : {}) });

test('R4-01: telemetry off stays off one and two views down (language, unsupported language, origin)', async () => {
  const rec = recorder();
  const kw = app({ enabled: true, fetch: rec.fetch });
  const off = clientWith(kw, { telemetry: false });
  // <kwayri-picker lang="it" data-telemetry="off">: the element's view, then the picker's language view of it.
  const itOff = clientWith(kw, { lang: 'it', telemetry: false });
  const views = {
    off,
    'off → ko': clientForLang(off, 'ko'),
    'off → ko → ja': clientForLang(clientForLang(off, 'ko'), 'ja'),
    'it+off → it': clientForLang(itOff, 'it'),
    'off → other origin': clientWith(off, { origin: 'https://mirror.example' }),
  };
  for (const [name, v] of Object.entries(views)) {
    assert.equal(v.telemetry, null, name);
    assert.equal(v.signal('pick', pick), false, name);
  }
  assert.equal(kw.signal('pick', pick), true, 'the app itself still counts');
  await kw.telemetry.flush();
  assert.deepEqual(rec.rows().map((r) => r[0]), ['aengkol-01-01'], 'only the app signal is sent');
  kw.close();
});

test('R4-01: telemetry on in a view (global off) keeps its project one and two views down', async () => {
  const rec = recorder();
  const kw = app(null);
  assert.equal(kw.telemetry, null);
  // <kwayri-picker lang="it" data-telemetry="on" data-telemetry-project="sub"> on a page without telemetry.
  const on = clientWith(kw, { lang: 'it', telemetry: { enabled: true, project: 'sub', fetch: rec.fetch } });
  const itOn = clientForLang(on, 'it');
  const koOn = clientForLang(itOn, 'ko');
  assert.ok(on.telemetry);
  assert.equal(itOn.telemetry, on.telemetry, 'one level down: the same sender');
  assert.equal(koOn.telemetry, on.telemetry, 'two levels down: the same sender');
  assert.equal(itOn.signal('pick', pick), true);
  assert.equal(koOn.signal('pick', { ...pick, stickerId: 'aengkol-01-02' }), true);
  assert.equal(kw.signal('pick', pick), false, 'the app stays off');
  assert.equal(await on.telemetry.flush(), true);
  assert.ok(rec.tickets().every((c) => c.body.project === 'sub') && rec.tickets().length > 0);
  assert.deepEqual(rec.rows().map((r) => [r[0], r[3]]).sort(), [['aengkol-01-01', 'en'], ['aengkol-01-02', 'ko']]);
  kw.close();
});

test('R4-01: views without their own setting share the app sender at any depth', () => {
  const rec = recorder();
  const kw = app({ enabled: true, fetch: rec.fetch });
  const ko = clientForLang(kw, 'ko');
  const ja = clientForLang(ko, 'ja');
  assert.equal(ko.telemetry, kw.telemetry);
  assert.equal(ja.telemetry, kw.telemetry);
  assert.equal(ja.lang, 'ja');
  kw.close();
});

const version = JSON.parse(readFileSync(FIXTURES + 'data/version.json', 'utf8'));
const h16 = (text) => createHash('sha256').update(text).digest('hex').slice(0, 16);

test('R4-02: asking again for a closed language view gives a live one', async () => {
  const storage = memoryStorage();
  let now = 1_000_000;
  const state = {};
  const kw = createKwayri({ lang: 'en', origin: ORIGIN, cache: { storage }, fetch: fixtureFetch(state), now: () => now });
  await kw.stickers.search('love');
  const ko1 = clientForLang(kw, 'ko');
  await ko1.stickers.search('사랑');
  ko1.close();
  const ko2 = clientForLang(kw, 'ko');
  assert.notEqual(ko2, ko1, 'not the closed view');
  assert.equal(clientForLang(kw, 'ko'), ko2, 'the live one is reused');
  const events = [];
  ko2.subscribe((e) => events.push(e.type));
  await ko2.stickers.search('사랑');
  // A new catalog with a changed Korean file: the live view gets it and hears the update.
  const file = JSON.parse(readFileSync(FIXTURES + `data/l/ko.${version.langs.ko}.json`, 'utf8'));
  const id = Object.keys(file.stickers)[0];
  file.stickers[id] = ['changed', ...file.stickers[id].slice(1)];
  const text = JSON.stringify(file);
  state.overrides = { '/data/version.json': JSON.stringify({ ...version, langs: { ...version.langs, ko: h16(text) } }), [`/data/l/ko.${h16(text)}.json`]: text };
  now += 2 * 24 * 3600e3;
  assert.equal(await kw.refresh(), true);
  assert.ok([...storage.map.keys()].some((k) => k.endsWith('kw2:lang:ko')), 'the Korean file stays on the device');
  assert.deepEqual(events, ['update']);
  kw.close();
});

test('R4-02: a closed telemetry view is replaced, not returned dead', async () => {
  const rec = recorder();
  const kw = app(null);
  const opts = { telemetry: { enabled: true, fetch: rec.fetch } };
  const t1 = clientWith(kw, opts);
  t1.close();
  const t2 = clientWith(kw, opts);
  assert.notEqual(t2, t1);
  assert.equal(t2.signal('pick', pick), true);
  kw.close();
});
