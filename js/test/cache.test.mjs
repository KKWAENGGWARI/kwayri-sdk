// Daily check, partial refresh, the last good copy and every failure the app must survive (docs/CACHE.md §3, DELIVERY.md §3.3).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { createKwayri } from '@kwayri/stickers';
import { FIXTURES, ORIGIN, fixtureFetch, memoryStorage, tick } from './helpers.mjs';

const version = JSON.parse(readFileSync(FIXTURES + 'data/version.json', 'utf8'));
const DAY = 24 * 3600e3;
const make = (storage, state, options = {}) => createKwayri({ lang: 'ko', origin: ORIGIN, watch: false, cache: { storage }, fetch: fixtureFetch(state), ...options });
const h16 = (text) => createHash('sha256').update(text).digest('hex').slice(0, 16);
const langPath = (l, v = version) => `/data/l/${l}.${v.langs[l]}.json`;
const readLang = (l) => readFileSync(FIXTURES + langPath(l).slice(1), 'utf8');
/** A new catalog where one language file changed (title of the first sticker). */
function newLang(l, title) {
  const file = JSON.parse(readLang(l));
  const first = Object.keys(file.stickers)[0];
  file.stickers[first] = [title, ...file.stickers[first].slice(1)];
  const text = JSON.stringify(file);
  const next = { ...version, langs: { ...version.langs, [l]: h16(text) } };
  return { next, text, first, path: `/data/l/${l}.${h16(text)}.json` };
}

test('creating a client uses no network; the first read fetches root, base, one language file', async () => {
  const state = {};
  const kw = make(memoryStorage(), state);
  await kw.ready();
  await tick(5);
  assert.deepEqual(state.log, []);
  await kw.stickers.search('사랑');
  assert.deepEqual(state.log.map((p) => p.replace(/\.[0-9a-f]{16}\.json$/, '')).sort(), ['/data/b', '/data/l/ko', '/data/version.json', `/data/withdrawn.json?v=${version.withdrawn}`]);
  kw.close();
});

test('a restarted app answers from the device cache without the network for a day', async () => {
  const storage = memoryStorage();
  let now = 1_000_000;
  const first = make(storage, {}, { now: () => now });
  await first.stickers.get('aengkol-01-01');
  await first.stickers.search('사랑');
  first.close();
  now += 23 * 3600e3;
  const state = { offline: true };
  const again = make(storage, state, { now: () => now });
  assert.equal((await again.stickers.get('aengkol-01-01')).id, 'aengkol-01-01');
  assert.ok((await again.stickers.search('사랑')).length > 0);
  assert.deepEqual(state.log, []);
  again.close();
});

test('after a day the check is one request, and 304 keeps everything', async () => {
  const storage = memoryStorage();
  let now = 1_000_000;
  const state = {};
  const kw = make(storage, state, { now: () => now });
  await kw.stickers.search('사랑');
  state.log.length = 0;
  now += DAY * 1.2;
  await kw.stickers.search('사랑');
  await tick(5);
  assert.deepEqual(state.log, ['/data/version.json']);
  kw.close();
});

test('offline on the very first run fails with NETWORK, then recovers on the next use', async () => {
  let now = 1_000_000;
  const state = { offline: true };
  const kw = make(memoryStorage(), state, { now: () => now });
  await assert.rejects(kw.stickers.get('aengkol-01-01'), { code: 'NETWORK' });
  state.offline = false;
  now += 11e3;
  assert.equal((await kw.stickers.get('aengkol-01-01')).id, 'aengkol-01-01');
  kw.close();
});

test('a changed language file is the only download; the update reaches subscribers', async () => {
  const storage = memoryStorage();
  let now = 1_000_000;
  const state = {};
  const kw = make(storage, state, { now: () => now });
  await kw.stickers.search('사랑');
  await kw.stickers.get('aengkol-01-01');
  const { next, text, first, path } = newLang('ko', '바뀐 제목');
  state.overrides = { '/data/version.json': JSON.stringify(next), [path]: text };
  state.log.length = 0;
  const events = [];
  kw.subscribe((e) => events.push(e));
  now += DAY * 2;
  assert.equal(await kw.refresh(), true);
  assert.deepEqual(state.log, ['/data/version.json', path]);
  assert.equal(events[0].type, 'update');
  const asset = (await kw.stickers.search('바뀐 제목'))[0];
  assert.equal(asset.id, first);
  kw.close();
});

test('a corrupt or missing new file keeps the last good set and does not switch the root', async () => {
  const storage = memoryStorage();
  let now = 1_000_000;
  const state = {};
  const kw = make(storage, state, { now: () => now });
  const before = (await kw.stickers.search('사랑')).map((a) => a.id);
  const { next, path } = newLang('ko', '깨진 판');
  for (const bad of ['{"v":2,"lang":"ko","stickers":{}}', 'not json', null]) {
    state.overrides = { '/data/version.json': JSON.stringify(next), [path]: bad ?? undefined };
    if (bad === null) state.status = { [path]: 500 };
    now += DAY * 2;
    assert.equal(await kw.refresh(), false);
    assert.deepEqual((await kw.stickers.search('사랑')).map((a) => a.id), before);
    assert.equal(JSON.parse(storage.map.get(`${ORIGIN}|kw2:root`)).data.langs.ko, version.langs.ko);
  }
  kw.close();
});

test('a language file that disappears from the catalog falls back along the chain', async () => {
  const state = {};
  const langs = { ...version.langs };
  delete langs.ja;
  state.overrides = { '/data/version.json': JSON.stringify({ ...version, langs }) };
  const kw = make(memoryStorage(), state, { lang: 'ja' });
  const asset = await kw.stickers.get('aengkol-01-01');
  assert.equal(asset.lang, 'en');
  assert.ok(!state.log.some((p) => p.startsWith('/data/l/ja')));
  kw.close();
});

test('a language file that fails to download falls back to English; titles never break drawing', async () => {
  const state = { status: { [langPath('ja')]: 404 } };
  const kw = make(memoryStorage(), state, { lang: 'ja' });
  const asset = await kw.stickers.get('aengkol-01-01');
  assert.equal(asset.lang, 'en');
  assert.equal(asset.title, 'Woohoo!');
  kw.close();
  // Every language file failing: titles fall back to ids, drawing still works, search finds nothing.
  const all = { status: Object.fromEntries(Object.keys(version.langs).map((l) => [langPath(l), 503])) };
  const bare = make(memoryStorage(), all, { lang: 'ja' });
  assert.deepEqual(await bare.stickers.search('love'), []);
  assert.equal((await bare.stickers.get('aengkol-01-01')).title, 'やったー！');
  bare.close();
});

test('switching language mid-session reuses base and downloads one language file', async () => {
  const storage = memoryStorage();
  const state = {};
  const ko = make(storage, state);
  await ko.stickers.search('사랑');
  ko.close();
  state.log.length = 0;
  const en = make(storage, state, { lang: 'en' });
  const [hit] = await en.stickers.search('love');
  assert.equal(hit.lang, 'en');
  assert.deepEqual(state.log, [langPath('en')]);
  en.close();
});

test('the device language is read again when the app comes back to the foreground', async () => {
  const { nodeEnv } = await import('../src/env-node.js');
  const { createClient } = await import('../src/client.js');
  let tags = ['ko-KR'];
  let wake;
  const env = { ...nodeEnv, languages: () => tags, onForeground: (fn) => { wake = fn; return () => {}; } };
  const state = {};
  const kw = createClient(env, { origin: ORIGIN, watch: false, cache: { storage: memoryStorage() }, fetch: fixtureFetch(state) });
  await kw.stickers.search('사랑');
  assert.equal(kw.lang, 'ko');
  const events = [];
  kw.subscribe((e) => events.push(e));
  tags = ['en-US'];
  wake();
  await tick(20);
  assert.equal(kw.lang, 'en');
  assert.ok(events.some((e) => e.type === 'update'));
  assert.equal((await kw.stickers.search('love'))[0].lang, 'en');
  kw.close();
});

test('a body that stops halfway times out and the app keeps its last good copy', async () => {
  const storage = memoryStorage();
  let now = 1_000_000;
  const state = {};
  const kw = make(storage, state, { now: () => now, timeout: 30 });
  await kw.stickers.search('사랑');
  state.hang = new Set(['/data/version.json']);
  now += DAY * 2;
  const started = Date.now();
  assert.equal(await kw.refresh(), false);
  assert.ok(Date.now() - started < 1000);
  assert.ok((await kw.stickers.search('사랑')).length > 0);
  kw.close();
  // First run with a hanging root: NETWORK, not a promise that never settles.
  const first = make(memoryStorage(), { hang: new Set(['/data/version.json']) }, { timeout: 30 });
  await assert.rejects(first.stickers.get('aengkol-01-01'), { code: 'NETWORK' });
  first.close();
});

test('a root that is null, an array or a newer format is ignored', async () => {
  for (const body of ['null', '[]', JSON.stringify({ ...version, v: 3 })]) {
    const storage = memoryStorage();
    let now = 1_000_000;
    const state = {};
    const kw = make(storage, state, { now: () => now });
    await kw.stickers.search('사랑');
    state.overrides = { '/data/version.json': body };
    now += DAY * 2;
    assert.equal(await kw.refresh(), false);
    assert.ok((await kw.stickers.search('사랑')).length > 0);
    kw.close();
  }
});

test('the root address is the frozen one for format 2 (delivery-roots.json, DELIVERY.md §6) and a non-format-2 body there only keeps the cache', async () => {
  const roots = JSON.parse(readFileSync(FIXTURES + 'delivery-roots.json', 'utf8')).roots;
  assert.equal(version.v, 2);
  const state = {};
  const kw = make(memoryStorage(), state);
  await kw.stickers.get('aengkol-01-01');
  assert.equal(state.log[0], '/' + roots[String(version.v)]);
  kw.close();
  // A format-3 body at the format-2 address is a bad deploy: no "update the SDK" hint (a new SDK reads format 3 from its own root).
  const warns = [];
  const orig = console.warn;
  console.warn = (...args) => warns.push(args.join(' '));
  try {
    const s2 = { overrides: { ['/' + roots['2']]: JSON.stringify({ ...version, v: 3 }) } };
    const kw3 = make(memoryStorage(), s2);
    await assert.rejects(kw3.stickers.get('aengkol-01-01'), { code: 'NETWORK' });
    kw3.close();
  } finally {
    console.warn = orig;
  }
  assert.deepEqual(warns, []);
});

test('429 and server errors wait before trying again (no request storm)', async () => {
  let now = 1_000_000;
  const state = {};
  const kw = make(memoryStorage(), state, { now: () => now });
  await kw.stickers.search('사랑');
  state.status = { '/data/version.json': 429 };
  now += DAY * 2;
  await kw.stickers.search('사랑');
  await tick(5);
  state.log.length = 0;
  for (let i = 0; i < 5; i += 1) await kw.stickers.search('사랑');
  now += 60e3;
  await kw.stickers.search('사랑');
  await tick(5);
  assert.deepEqual(state.log, []);
  now += 120e3;
  await kw.stickers.search('사랑');
  await tick(5);
  assert.deepEqual(state.log, ['/data/version.json']);
  kw.close();
});

test('a clock moved backwards counts as stale', async () => {
  let now = 10 * DAY;
  const state = {};
  const kw = make(memoryStorage(), state, { now: () => now });
  await kw.stickers.search('사랑');
  state.log.length = 0;
  now -= 3 * DAY;
  await kw.stickers.search('사랑');
  await tick(5);
  assert.deepEqual(state.log, ['/data/version.json']);
  kw.close();
});

test('an old kw1 cache is not read', async () => {
  const storage = memoryStorage();
  storage.map.set(`${ORIGIN}|kw1:index`, JSON.stringify({ h: null, data: { stickers: [{ id: 'x-01-01', k: ['사랑'] }] } }));
  const kw = make(storage, {});
  assert.ok(!(await kw.stickers.search('사랑')).some((a) => a.id === 'x-01-01'));
  kw.close();
});

test('withdrawn stickers disappear from get, search, collections and recent', async () => {
  const storage = memoryStorage();
  const state = {};
  const kw = make(storage, state);
  await kw.stickers.remember('aengkol-01-01');
  await kw.stickers.get('jureunat-01-02');
  assert.equal(storage.map.has(`${ORIGIN}|kw2:pack:jureunat-01`), true);
  assert.ok((await kw.stickers.search('yes')).some((a) => a.id === 'aengkol-01-01'));
  const w = JSON.stringify({ v: 1, stickers: ['aengkol-01-01'], packs: ['jureunat-01'], variants: [] });
  state.overrides = { '/data/version.json': JSON.stringify({ ...version, withdrawn: h16(w) }), '/data/withdrawn.json': w };
  const events = [];
  kw.subscribe((e) => events.push(e));
  assert.equal(await kw.refresh(), true);
  assert.ok(events.some((e) => e.withdrawn));
  await assert.rejects(kw.stickers.get('aengkol-01-01'), { code: 'WITHDRAWN' });
  await assert.rejects(kw.stickers.get('jureunat-01-02'), { code: 'WITHDRAWN' });
  assert.ok(!(await kw.stickers.search('yes')).some((a) => a.id === 'aengkol-01-01'));
  assert.ok(!(await kw.stickers.collections()).some((c) => c.id === 'jureunat-01'));
  assert.deepEqual(await kw.stickers.recent(), []);
  assert.equal(storage.map.has(`${ORIGIN}|kw2:pack:jureunat-01`), false);
  kw.close();
  const again = make(storage, { offline: true });
  await assert.rejects(again.stickers.get('aengkol-01-01'), { code: 'WITHDRAWN' });
  again.close();
});

test('cache: false keeps working in memory only', async () => {
  const kw = createKwayri({ origin: ORIGIN, watch: false, cache: false, fetch: fixtureFetch() });
  assert.equal((await kw.stickers.get('aengkol-01-01')).id, 'aengkol-01-01');
  kw.close();
});

test('a storage that throws does not break reads', async () => {
  const broken = { get() { throw new Error('quota'); }, set() { throw new Error('quota'); }, delete() { throw new Error('quota'); } };
  const kw = make(broken, {});
  assert.equal((await kw.stickers.get('aengkol-01-01')).id, 'aengkol-01-01');
  await tick();
  kw.close();
});

test('Node keeps its cache in a folder', async () => {
  const { mkdtempSync, readdirSync, rmSync } = await import('node:fs');
  const { tmpdir } = await import('node:os');
  const dir = mkdtempSync(tmpdir() + '/kwayri-test-');
  const kw = createKwayri({ origin: ORIGIN, watch: false, cache: { dir }, fetch: fixtureFetch() });
  await kw.stickers.get('aengkol-01-01');
  kw.close();
  assert.ok(readdirSync(dir).some((f) => f.includes('pack')));
  const state = { offline: true };
  const again = createKwayri({ origin: ORIGIN, watch: false, cache: { dir }, fetch: fixtureFetch(state) });
  assert.equal((await again.stickers.get('aengkol-01-01')).id, 'aengkol-01-01');
  again.close();
  rmSync(dir, { recursive: true, force: true });
});

test('the root may move data files and images to another https host without a new SDK', async () => {
  const hosts = [];
  const inner = fixtureFetch({ overrides: { '/data/version.json': JSON.stringify({ ...version, files: 'https://cdn.test/' }) } });
  const kw = make(memoryStorage(), {}, { fetch: (url, init) => { hosts.push(new URL(url).host + new URL(url).pathname.replace(/\.[0-9a-f]{16}\.json$/, '')); return inner(url, init); } });
  const asset = await kw.stickers.get('aengkol-01-01');
  assert.ok(asset.files.every((f) => f.url.startsWith('https://cdn.test/media/')));
  assert.deepEqual(hosts.filter((h) => h.endsWith('version.json')), ['stickers.test/data/version.json']);
  assert.ok(hosts.filter((h) => !h.endsWith('version.json')).every((h) => h.startsWith('cdn.test/')), hosts.join('\n'));
  kw.close();
  // http (not https) is ignored.
  const plain = make(memoryStorage(), { overrides: { '/data/version.json': JSON.stringify({ ...version, files: 'http://cdn.test' }) } });
  assert.ok((await plain.stickers.get('aengkol-01-01')).files[0].url.startsWith(ORIGIN));
  plain.close();
});

test('a sticker from a pack newer than the device catalog triggers one early check (at most every 10 minutes)', async () => {
  let now = 1_000_000;
  const state = {};
  const kw = make(memoryStorage(), state, { now: () => now });
  await kw.draw('aengkol-01-01');
  now += 11 * 60e3;
  state.log.length = 0;
  await assert.rejects(kw.draw('newpack-01-01'), { code: 'NOT_FOUND' });
  assert.deepEqual(state.log.filter((p) => p === '/data/version.json'), ['/data/version.json']);
  state.log.length = 0;
  await assert.rejects(kw.draw('newpack-01-02'), { code: 'NOT_FOUND' });
  assert.deepEqual(state.log, []);
  kw.close();
});

test('switching language while offline keeps the language file the device already has', async () => {
  const { nodeEnv } = await import('../src/env-node.js');
  const { createClient } = await import('../src/client.js');
  let tags = ['de-DE'];
  let wake;
  const env = { ...nodeEnv, languages: () => tags, onForeground: (fn) => { wake = fn; return () => {}; } };
  const state = {};
  const kw = createClient(env, { origin: ORIGIN, cache: { storage: memoryStorage() }, fetch: fixtureFetch(state) });
  const before = await kw.stickers.emotions();
  assert.ok(before.length > 0);
  state.offline = true;
  tags = ['ja-JP'];
  wake();
  await tick(20);
  assert.deepEqual(await kw.stickers.emotions(), before);
  kw.close();
});

test('a lost withdrawal list is fetched on first use (0 requests on createClient) and on 304 check', async () => {
  const storage = memoryStorage();
  const w = JSON.stringify({ v: 1, stickers: ['aengkol-01-01'], packs: [], variants: [] });
  const state = { overrides: { '/data/version.json': JSON.stringify({ ...version, withdrawn: h16(w) }), '/data/withdrawn.json': w } };
  const kw = make(storage, state);
  await kw.stickers.search('사랑');
  kw.close();

  // Drop stored withdrawal list: createClient + ready() must still make 0 network requests (DELIVERY §7.1).
  storage.map.delete(`${ORIGIN}|kw2:withdrawn`);
  state.log.length = 0;
  const again = make(storage, state);
  await again.ready();
  await tick(10);
  assert.deepEqual(state.log, []);
  await assert.rejects(again.stickers.get('aengkol-01-01'), { code: 'WITHDRAWN' });
  assert.ok(state.log.some((p) => p.startsWith('/data/withdrawn.json')));
  again.close();

  // Also recovered during a 304 check when the stored withdrawal hash is missing.
  storage.map.delete(`${ORIGIN}|kw2:withdrawn`);
  state.log.length = 0;
  const third = make(storage, state);
  const events = [];
  third.subscribe((e) => events.push(e));
  assert.equal(await third.refresh(), true);
  assert.ok(state.log.some((p) => p.startsWith('/data/withdrawn.json')));
  assert.ok(events.some((e) => e.type === 'update' && e.withdrawn));
  await assert.rejects(third.stickers.get('aengkol-01-01'), { code: 'WITHDRAWN' });
  third.close();
});

test('refresh() bypasses failure and file cooldowns immediately while respecting 429 Retry-After (S3)', async () => {
  let now = 1_000_000;
  // 1) First-run offline: refresh() recovers immediately without waiting 10s.
  const s1 = { offline: true };
  const kw1 = make(memoryStorage(), s1, { now: () => now });
  await assert.rejects(kw1.stickers.collections(), { code: 'NETWORK' });
  s1.offline = false;
  now += 500;
  assert.equal(await kw1.refresh(), true);
  assert.equal((await kw1.stickers.collections()).length, 3);
  kw1.close();

  // 2) Failed pack detail file (60s file cooldown): refresh() clears file cooldown immediately.
  const packPath = `/data/p/aengkol-01.${JSON.parse(readFileSync(FIXTURES + `data/b.${version.base}.json`, 'utf8')).packs.find((p) => p.slug === 'aengkol-01').detail}.json`;
  const s2 = { status: { [packPath]: 503 } };
  const kw2 = make(memoryStorage(), s2, { now: () => now });
  await assert.rejects(kw2.stickers.collection('aengkol-01'), { code: 'NETWORK' });
  delete s2.status[packPath];
  now += 500;
  // Still in 1m file cooldown before refresh()
  await assert.rejects(kw2.stickers.collection('aengkol-01'), { code: 'NETWORK' });
  assert.equal(await kw2.refresh(), true);
  assert.equal((await kw2.stickers.collection('aengkol-01')).items.length, 24);
  kw2.close();

  // 3) 429 Retry-After (120s) is respected even by refresh().
  const s3 = { status: { '/data/version.json': 429 } };
  const kw3 = make(memoryStorage(), s3, { now: () => now });
  await assert.rejects(kw3.stickers.collections(), { code: 'NETWORK' });
  delete s3.status['/data/version.json'];
  s3.log.length = 0;
  now += 30e3;
  assert.equal(await kw3.refresh(), false);
  assert.deepEqual(s3.log, []);
  now += 95e3;
  assert.equal(await kw3.refresh(), true);
  assert.deepEqual(s3.log.slice(0, 1), ['/data/version.json']);
  kw3.close();
});

test('full() re-checks withdrawn after check() and refreshVariants forgets variants when removed (R52c)', async () => {
  let now = 1_000_000;
  const storage = memoryStorage();
  const state = {};
  const kw = make(storage, state, { now: () => now });
  await kw.stickers.variants('bongkkori-01-02');
  assert.equal(storage.map.has(`${ORIGIN}|kw2:variants`), true);
  assert.equal(storage.map.has(`${ORIGIN}|kw2:variant:bongkkori-01-02`), true);

  // New root removes variants and withdraws a sticker from an unknown pack.
  const w = JSON.stringify({ v: 1, stickers: ['newpack-01-01'], packs: [], variants: [] });
  const next = { ...version, withdrawn: h16(w) };
  delete next.variants;
  state.overrides = { '/data/version.json': JSON.stringify(next), '/data/withdrawn.json': w };
  now += 15 * 60e3;
  // Unknown pack triggers check(), which brings back the withdrawal -> must throw WITHDRAWN (not NOT_FOUND).
  await assert.rejects(kw.stickers.get('newpack-01-01'), { code: 'WITHDRAWN' });
  assert.equal(storage.map.has(`${ORIGIN}|kw2:variants`), false);
  assert.equal(storage.map.has(`${ORIGIN}|kw2:variant:bongkkori-01-02`), false);
  kw.close();
});

test('Node folder storage handles concurrent writes to the same key without tmp collisions (R52d)', async () => {
  const { mkdtempSync, readdirSync, rmSync } = await import('node:fs');
  const { tmpdir } = await import('node:os');
  const { nodeEnv } = await import('../src/env-node.js');
  const dir = mkdtempSync(tmpdir() + '/kwayri-node-');
  const store = nodeEnv.storage({ dir });
  await Promise.all(Array.from({ length: 10 }, (_, i) => store.set('kw2:same', JSON.stringify({ i }))));
  const files = readdirSync(dir);
  assert.ok(!files.some((f) => f.endsWith('.tmp')), files.join(', '));
  assert.ok(JSON.parse(await store.get('kw2:same')).i >= 0);
  rmSync(dir, { recursive: true, force: true });
});
