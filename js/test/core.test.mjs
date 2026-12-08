import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { createKwayri, languageChain, matchLanguage, pickFile, toAsset, ATTRIBUTION } from '@kwayri/stickers';
import { FIXTURES, ORIGIN, fixtureFetch, memoryStorage } from './helpers.mjs';

const json = (rel) => JSON.parse(readFileSync(FIXTURES + rel, 'utf8'));
const version = json('data/version.json');
const langFile = (l) => json(`data/l/${l}.${version.langs[l]}.json`);
const base = json(`data/b.${version.base}.json`);
const detail = (slug) => json(`data/p/${readdirSync(FIXTURES + 'data/p').find((f) => f.startsWith(slug + '.'))}`);
const client = (options = {}, state = {}) => createKwayri({ origin: ORIGIN, watch: false, cache: { storage: memoryStorage() }, fetch: fixtureFetch(state), ...options });

test('language matching, the fallback chain and a catalog list that grows', () => {
  assert.equal(matchLanguage('ko-KR'), 'ko');
  assert.equal(matchLanguage('KO'), 'ko');
  assert.equal(matchLanguage('zh-TW'), 'zh-Hant');
  assert.equal(matchLanguage('zh-hant'), 'zh-Hant');
  assert.equal(matchLanguage('zh-CN'), 'zh-Hans');
  assert.equal(matchLanguage('pt-PT'), 'pt-BR');
  assert.equal(matchLanguage('pt_br'), 'pt-BR');
  assert.equal(matchLanguage('in-ID'), 'id');
  assert.equal(matchLanguage('in'), 'id');
  assert.equal(matchLanguage('en_GB'), 'en');
  assert.equal(matchLanguage('ES-419', ['es', 'es-419']), 'es-419');
  assert.equal(matchLanguage('ar'), null);
  assert.equal(matchLanguage('ar-EG', ['ko', 'en', 'ar']), 'ar');
  assert.equal(matchLanguage('zh-TW', ['ko', 'en']), null);
  assert.deepEqual(languageChain('ko-KR'), ['ko', 'en']);
  assert.deepEqual(languageChain('pt-PT'), ['pt-BR', 'pt', 'en', 'ko']);
  assert.deepEqual(languageChain('ar'), ['en', 'ko']);
});

test('get() returns a complete Asset in the requested language from one pack detail', async () => {
  const state = {};
  const kw = client({ lang: 'en' }, state);
  const asset = await kw.stickers.get('aengkol-01-01');
  assert.equal(asset.kind, 'sticker');
  assert.equal(asset.lang, 'en');
  assert.equal(asset.title, 'Woohoo!');
  assert.equal(asset.collection.id, 'aengkol-01');
  assert.equal(asset.collection.name, 'Drama Queen Peacock');
  assert.ok(asset.keywords.includes('yay'));
  assert.deepEqual(asset.attribution, ATTRIBUTION);
  assert.equal(asset.license.url, 'https://stickers.kwayri.ai/license');
  assert.equal(asset.links.page, 'https://stickers.kwayri.ai/s/aengkol-01-01');
  assert.equal(asset.credentials.c2pa, true);
  assert.equal(asset.variant, null);
  for (const f of asset.files) assert.match(f.url, /^https:\/\/stickers\.test\/media\/aengkol-01\/(presets\/)?kwayri-aengkol-01-01\./);
  assert.deepEqual(asset.files.slice(0, 2).map((f) => f.preset), ['original', 'thumb']);
  assert.ok(asset.files.some((f) => f.preset === 'discord'));
  // Root, base, one language file and one pack detail — nothing else, and no old catalog file.
  assert.deepEqual(state.log.map((p) => p.replace(/\.[0-9a-f]{16}\.json$/, '')).sort(), ['/data/b', '/data/l/en', '/data/p/aengkol-01', '/data/version.json', `/data/withdrawn.json?v=${version.withdrawn}`]);
  kw.close();
});

test('every Asset field is present and an unsupported language falls back to English', async () => {
  const kw = client({ lang: 'ar' });
  const asset = await kw.stickers.get('jureunat-01-01');
  assert.equal(asset.lang, 'en');
  for (const key of ['id', 'kind', 'collection', 'title', 'keywords', 'usage', 'lang', 'animated', 'motionAvailable', 'files', 'attribution', 'license', 'credentials', 'links', 'variant']) assert.ok(key in asset, key);
  kw.close();
});

test('the public files carry codes, never addresses', () => {
  for (const rel of [`data/b.${version.base}.json`, `data/l/en.${version.langs.en}.json`]) assert.ok(!readFileSync(FIXTURES + rel, 'utf8').includes('media/'), rel);
  for (const f of readdirSync(FIXTURES + 'data/p')) assert.ok(!readFileSync(FIXTURES + 'data/p/' + f, 'utf8').includes('media/'), f);
  // base has thumbnails only — originals live in the pack details, motions only in the motion-only variant files.
  assert.deepEqual(Object.keys(base.stickers[0]).sort(), ['id', 't']);
});

test('the same Asset from a pack-detail sticker and a base row', () => {
  const file = langFile('ko');
  const d = detail('bongkkori-01');
  const sticker = d.stickers.find((s) => s.id === 'bongkkori-01-02');
  const row = base.stickers.find((s) => s.id === 'bongkkori-01-02');
  const ctx = { origin: ORIGIN, site: 'https://stickers.kwayri.ai', lang: file, pack: base.packs.find((p) => p.slug === 'bongkkori-01') };
  const a = toAsset(sticker, { ...ctx, detail: d });
  const b = toAsset(row, ctx);
  for (const k of ['title', 'lang', 'collection', 'animated', 'motionAvailable', 'links', 'credentials']) assert.deepEqual(b[k], a[k], k);
  // Motion is opt-in (docs/ASSET.md §1): the default Asset is still, with a hint that a motion exists.
  assert.equal(a.animated, false);
  assert.equal(a.motionAvailable, true);
  assert.equal(pickFile(b, { size: 64, scale: 2, animate: false }).url, pickFile(a, { size: 64, scale: 2, animate: false }).url);
  // A code that does not belong to this sticker is dropped instead of breaking the Asset.
  const broken = toAsset({ ...sticker, files: [{ f: row.t, w: 360, h: 360, preset: 'original' }, ...sticker.files.slice(1)] }, { ...ctx, detail: d });
  assert.ok(broken.files.every((f) => f.preset !== 'original' || f.url.includes('bongkkori-01-02')));
});

test('motion is opt-in: the default path never carries a motion address; { motion: "include" } adds the official motion', async () => {
  // The public pack details carry the a:1 mark only — the motion file lives in the motion-only variant files.
  for (const f of readdirSync(FIXTURES + 'data/p')) {
    for (const s of JSON.parse(readFileSync(FIXTURES + 'data/p/' + f, 'utf8')).stickers) {
      assert.ok(s.files.every((x) => !['motion', 'once', 'sheet'].includes(x.preset)), `${f} ${s.id}`);
    }
  }
  const state = {};
  const kw = client({ lang: 'en' }, state);
  const still = await kw.stickers.get('bongkkori-01-02');
  assert.equal(still.animated, false);
  assert.equal(still.motionAvailable, true);
  assert.ok(still.files.every((f) => f.preset !== 'motion'));
  assert.ok(state.log.every((p) => !p.includes('/variants/')), 'the default get() does not load motion files');
  assert.equal((await kw.stickers.get('aengkol-01-01')).motionAvailable, false);
  const moving = await kw.stickers.get('bongkkori-01-02', { motion: 'include' });
  assert.equal(moving.animated, true);
  assert.equal(moving.motionAvailable, true);
  const official = await kw.stickers.variant('bongkkori-01-02', 'k-bongkkori-01-02');
  assert.equal(moving.files.find((f) => f.preset === 'motion').url, official.files.motion.url);
  assert.equal(pickFile(moving, { size: 64 }).url, official.files.motion.url);
  assert.equal(pickFile(still, { size: 64, scale: 2 }).preset, 'thumb', 'a still Asset draws still even with animate left on');
  const pack = await kw.stickers.collection('bongkkori-01');
  assert.ok(pack.items.every((a) => a.animated === false));
  const packMoving = await kw.stickers.collection('bongkkori-01', { motion: 'include' });
  assert.equal(packMoving.items.find((a) => a.id === 'bongkkori-01-02').animated, true);
  const found = await kw.stickers.search('사랑');
  assert.ok(found.every((a) => a.animated === false && a.files.every((f) => f.preset === 'thumb')));
  kw.close();
  // Older pack details that still list a motion file: dropped unless asked for.
  const legacy = { id: 'bongkkori-01-02', files: [{ f: base.stickers.find((r) => r.id === 'bongkkori-01-02').t, w: 180, h: 180, preset: 'thumb' }, { url: 'https://stickers.test/media/x.webp', w: 360, h: 360, preset: 'motion' }] };
  const ctx = { origin: ORIGIN, site: 'https://stickers.kwayri.ai', lang: null };
  assert.deepEqual(toAsset(legacy, ctx).files.map((f) => f.preset), ['thumb']);
  assert.equal(toAsset(legacy, ctx).motionAvailable, true);
  assert.deepEqual(toAsset(legacy, { ...ctx, motion: 'include' }).files.map((f) => f.preset), ['thumb', 'motion']);
});

test('pickFile follows size × scale and ignores download presets', () => {
  const asset = { files: [
    { preset: 'original', w: 360, url: 'o' }, { preset: 'thumb', w: 180, url: 't' }, { preset: 'discord', w: 512, url: 'd' }, { preset: 'motion', w: 360, url: 'm' },
  ] };
  assert.equal(pickFile(asset, { size: 64, scale: 2, animate: false }).url, 't');
  assert.equal(pickFile(asset, { size: 64, scale: 3, animate: false }).url, 'o');
  assert.equal(pickFile(asset, { size: 300, scale: 3, animate: false }).url, 'o');
  assert.equal(pickFile(asset, { animate: false }).url, 'o');
  assert.equal(pickFile(asset, { size: 64 }).url, 'm');
});

test('collections, collection and emotions', async () => {
  const kw = client({ lang: 'ja' });
  const list = await kw.stickers.collections();
  assert.equal(list.length, 3);
  assert.match(list[0].cover, /^https:\/\/stickers\.test\/media\/.+-cover\.[0-9a-f]{8}\.webp$/);
  const one = await kw.stickers.collection('aengkol-01');
  assert.equal(one.items.length, 24);
  assert.equal(one.items[0].lang, 'ja');
  const chips = await kw.stickers.emotions();
  assert.deepEqual(chips, langFile('ja').chips.map((c) => ({ id: c.id, label: c.label })));
  kw.close();
});

test('unknown stickers fail with NOT_FOUND', async () => {
  const kw = client();
  await assert.rejects(kw.stickers.get('aengkol-01-99'), { code: 'NOT_FOUND' });
  await assert.rejects(kw.stickers.get('nope-01-01'), { code: 'NOT_FOUND' });
  kw.close();
});

test('recent stickers stay on the device, newest first, without duplicates', async () => {
  const storage = memoryStorage();
  const kw = client({ cache: { storage } });
  await kw.stickers.remember('aengkol-01-01');
  await kw.stickers.remember('bongkkori-01-02');
  await kw.stickers.remember('aengkol-01-01');
  assert.deepEqual(await kw.stickers.recent(), ['aengkol-01-01', 'bongkkori-01-02']);
  const again = client({ cache: { storage } });
  assert.deepEqual(await again.stickers.recent(), ['aengkol-01-01', 'bongkkori-01-02']);
  kw.close();
  again.close();
});

test('a key does not change where the catalog comes from: the same daily static delivery', async () => {
  const state = {};
  const kw = client({ key: 'kw_pk_live_test', lang: 'en' }, state);
  assert.equal((await kw.stickers.get('aengkol-01-01')).title, 'Woohoo!');
  assert.ok((await kw.stickers.search('love')).length > 0);
  assert.ok(state.log.every((p) => p.startsWith('/data/')), state.log.join('\n'));
  kw.close();
});

test('drawing a sticker needs no language file: base and one pack detail, title in the device language', async () => {
  const state = {};
  const kw = client({ lang: 'ja' }, state);
  const asset = await kw.draw('aengkol-01-01');
  assert.equal(asset.lang, 'ja');
  assert.equal(asset.title, 'やったー！');
  assert.ok(asset.files.some((f) => f.preset === 'original'));
  assert.ok(!state.log.some((p) => p.startsWith('/data/l/')), state.log.join('\n'));
  // A later daily check on this device does not start downloading language files either.
  assert.equal(await kw.refresh(), true);
  assert.ok(!state.log.some((p) => p.startsWith('/data/l/')));
  kw.close();
});
