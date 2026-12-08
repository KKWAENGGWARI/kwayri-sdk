// A picker in another language (clientForLang / clientWith, R46) is a language view of the app's client: one catalog check,
// one cache, one telemetry, one recent list — only the language file differs (red team round 2, B§2-3 · C#3).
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
const count = (log, part) => log.filter((p) => p.includes(part)).length;
const langKeys = (storage) => [...storage.map.keys()].filter((k) => k.includes('kw2:lang:')).map((k) => k.split('kw2:')[1]).sort();

/** A new catalog where the Korean language file changed (title of its first sticker). */
function newKorean(title) {
  const file = JSON.parse(readFileSync(FIXTURES + `data/l/ko.${version.langs.ko}.json`, 'utf8'));
  const first = Object.keys(file.stickers)[0];
  file.stickers[first] = [title, ...file.stickers[first].slice(1)];
  const text = JSON.stringify(file);
  return { next: { ...version, langs: { ...version.langs, ko: h16(text) } }, text, first, path: `/data/l/ko.${h16(text)}.json` };
}

test('a language view starting with the app client shares one catalog check, one base and one telemetry', async () => {
  const state = {};
  const app = make(memoryStorage(), state, { telemetry: true });
  const ko = clientForLang(app, 'ko');
  assert.equal(clientForLang(app, 'ko'), ko, 'one view per language');
  assert.equal(clientForLang(app, 'en'), app, 'the same language is the client itself');
  const [enPacks, koPacks] = await Promise.all([app.stickers.collections(), ko.stickers.collections()]);
  assert.equal(count(state.log, '/data/version.json'), 1);
  assert.equal(count(state.log, '/data/b.'), 1);
  assert.equal(count(state.log, '/data/l/en.'), 1);
  assert.equal(count(state.log, '/data/l/ko.'), 1);
  assert.equal(app.lang, 'en');
  assert.equal(ko.lang, 'ko');
  assert.notEqual(enPacks[0].name, koPacks[0].name, 'each view names packs in its own language');
  assert.ok(app.telemetry);
  assert.equal(ko.telemetry, app.telemetry, 'one telemetry sender');
  app.close();
});

test("a language view's catalog update keeps the app client's language file (no delete, no re-download)", async () => {
  const storage = memoryStorage();
  let now = 1_000_000;
  const state = {};
  const app = make(storage, state, { now: () => now });
  const ko = clientForLang(app, 'ko');
  await app.stickers.search('love');
  await ko.stickers.search('사랑');
  assert.deepEqual(langKeys(storage), ['lang:en', 'lang:ko']);
  const appEvents = [];
  app.subscribe((e) => appEvents.push(e.type));
  const { next, text, first, path } = newKorean('바뀐 제목');
  state.overrides = { '/data/version.json': JSON.stringify(next), [path]: text };
  state.log.length = 0;
  now += DAY * 2;
  assert.equal(await ko.refresh(), true);
  assert.deepEqual(state.log, ['/data/version.json', path], 'only the changed Korean file');
  assert.deepEqual(langKeys(storage), ['lang:en', 'lang:ko'], 'the English file stays on the device');
  assert.deepEqual(appEvents, ['update'], 'the app client redraws too');
  assert.equal((await ko.stickers.search('바뀐 제목'))[0].id, first);
  state.offline = true;
  state.log.length = 0;
  assert.ok((await app.stickers.search('love')).length > 0);
  assert.deepEqual(state.log, [], 'English search still answers from the device');
  app.close();
});

test('a restarted app keeps both languages across its daily check', async () => {
  const storage = memoryStorage();
  let now = 1_000_000;
  const first = make(storage, {}, { now: () => now });
  await first.stickers.search('love');
  await clientForLang(first, 'ko').stickers.search('사랑');
  first.close();
  now += DAY * 2;
  const state = {};
  const app = make(storage, state, { now: () => now });
  const ko = clientForLang(app, 'ko');
  const { next, text, path } = newKorean('다시 바뀐 제목');
  state.overrides = { '/data/version.json': JSON.stringify(next), [path]: text };
  await Promise.all([app.stickers.search('love'), ko.stickers.search('사랑')]);
  assert.deepEqual(langKeys(storage), ['lang:en', 'lang:ko']);
  assert.equal(count(state.log, '/data/l/en.'), 0, 'the English file was never downloaded again');
  app.close();
});

test("remember() in a language view is the app client's recent list and reaches its subscribers", async () => {
  const app = make(memoryStorage(), {});
  const ko = clientForLang(app, 'ko');
  const appEvents = [];
  const koEvents = [];
  app.subscribe((e) => appEvents.push(e.type));
  ko.subscribe((e) => koEvents.push(e.type));
  await ko.stickers.remember('aengkol-01-01');
  assert.deepEqual(await app.stickers.recent(), ['aengkol-01-01']);
  await app.stickers.remember('aengkol-01-02');
  assert.deepEqual(await ko.stickers.recent(), ['aengkol-01-02', 'aengkol-01-01']);
  assert.deepEqual(appEvents, ['recent', 'recent']);
  assert.deepEqual(koEvents, ['recent', 'recent']);
  app.close();
});

test('another origin is a separate client with its own cache; closing the app client closes every view', async () => {
  const app = make(memoryStorage(), {});
  const other = clientWith(app, { origin: 'https://mirror.example' });
  assert.notEqual(other, app);
  assert.equal(other.origin, 'https://mirror.example');
  const ko = clientForLang(app, 'ko');
  const heard = [];
  ko.subscribe((e) => heard.push(e.type));
  app.close();
  await app.stickers.remember('aengkol-01-01');
  assert.deepEqual(heard, [], 'a closed client tells no one');
});
