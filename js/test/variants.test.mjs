import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { chooseVariant, createKwayri, playFile, resolveVariant, withVariant } from '@kwayri/stickers';
import { FIXTURES, ORIGIN, fixtureFetch, memoryStorage } from './helpers.mjs';

const version = JSON.parse(readFileSync(FIXTURES + 'data/version.json', 'utf8'));
const make = (state = {}, storage = memoryStorage()) => createKwayri({ lang: 'en', origin: ORIGIN, watch: false, cache: { storage }, fetch: fixtureFetch(state) });

test('variants come in best order with absolute files', async () => {
  const kw = make();
  const list = await kw.stickers.variants('bongkkori-01-02');
  assert.deepEqual(list.map((v) => v.id), ['v_alice_wave', 'v_bob_hop', 'k-bongkkori-01-02']);
  assert.ok(list[0].files.motion.url.startsWith(ORIGIN + '/media/'));
  assert.equal(list[0].files.once.preset, 'once');
  assert.equal(list[0].creator.handle, 'alice');
  assert.deepEqual(await kw.stickers.variants('aengkol-01-02'), []);
  kw.close();
});

test('resolveVariant: off, best, an id, by, random without repeating', async () => {
  const kw = make();
  const id = 'bongkkori-01-02';
  assert.equal(await kw.stickers.resolveVariant(id, { animate: 'off' }), null);
  assert.equal(await kw.stickers.resolveVariant(id), 'v_alice_wave');
  assert.equal(await kw.stickers.resolveVariant(id, { animate: 'v_bob_hop' }), 'v_bob_hop');
  assert.equal(await kw.stickers.resolveVariant(id, { animate: 'v_gone' }), null);
  assert.equal(await kw.stickers.resolveVariant(id, { animate: 'best', by: 'u_bob' }), 'v_bob_hop');
  assert.equal(await kw.stickers.resolveVariant(id, { animate: 'best', by: 'u_nobody' }), null);
  for (let i = 0; i < 20; i += 1) {
    const next = await kw.stickers.resolveVariant(id, { animate: 'random', previousVariantId: 'v_alice_wave' });
    assert.notEqual(next, 'v_alice_wave');
  }
  assert.equal(await kw.stickers.resolveVariant('aengkol-01-01', { animate: 'random', previousVariantId: 'v_bob_spin' }), 'v_bob_spin');
  assert.equal(await kw.stickers.resolveVariant('aengkol-01-02', { animate: 'random' }), null);
  assert.equal(await resolveVariant(id, { client: kw, animate: 'best' }), 'v_alice_wave');
  kw.close();
});

test('chooseVariant is deterministic with an injected random', () => {
  const list = [{ id: 'a', creatorId: 'x' }, { id: 'b', creatorId: 'y' }, { id: 'c', creatorId: 'x' }];
  assert.equal(chooseVariant(list, { animate: 'random', random: () => 0.99 }), 'c');
  assert.equal(chooseVariant(list, { animate: 'random', previousVariantId: 'a', random: () => 0 }), 'b');
  assert.equal(chooseVariant(list, { animate: true }), 'a');
  assert.equal(chooseVariant(list, { animate: false }), null);
});

test('playFile uses the play-once file for repeat=1 when there is one', async () => {
  const kw = make();
  const [alice, bob] = await kw.stickers.variants('bongkkori-01-02');
  assert.equal(playFile(alice, { repeat: 1 }).preset, 'once');
  assert.equal(playFile(alice).preset, 'motion');
  assert.equal(playFile(bob, { repeat: 1 }).preset, 'motion');
  kw.close();
});

test('withVariant follows S2 attribution rules for contributor, official and anonymous variants', async () => {
  const kw = make();
  const asset = await kw.stickers.get('bongkkori-01-02');
  const alice = await kw.stickers.variant('bongkkori-01-02', 'v_alice_wave');
  const credited = withVariant(asset, alice);
  assert.equal(credited.attribution.text, 'AI sticker by Kwayri · Animation by @alice');
  assert.ok(credited.attribution.html.includes('https://stickers.kwayri.ai/@alice'));
  assert.equal(credited.variant.id, 'v_alice_wave');

  // Official Kwayri motion: no "Animation by" suffix and no /@kwayri link.
  const official = await kw.stickers.variant('bongkkori-01-02', 'k-bongkkori-01-02');
  const offCredited = withVariant(asset, official);
  assert.equal(offCredited.attribution.text, 'AI sticker by Kwayri');
  assert.equal(offCredited.attribution.html, '<a href="https://kwayri.ai">AI sticker by Kwayri</a>');
  assert.ok(!offCredited.attribution.html.includes('/@kwayri'));

  // Anonymous contributor: never exposes creatorId (cr_…).
  const anon = { ...alice, id: 'v_anon', creatorId: 'cr_9f8e7d', creator: { id: 'cr_9f8e7d', handle: null, name: null } };
  const anonCredited = withVariant(asset, anon, 'https://stickers.kwayri.ai');
  assert.equal(anonCredited.attribution.text, 'AI sticker by Kwayri · Animation by a Kwayri animator');
  assert.equal(anonCredited.attribution.html, '<a href="https://kwayri.ai">AI sticker by Kwayri</a> · <a href="https://stickers.kwayri.ai">Animation by a Kwayri animator</a>');
  assert.ok(!anonCredited.attribution.text.includes('cr_9f8e7d'));
  assert.ok(!anonCredited.attribution.html.includes('cr_9f8e7d'));
  kw.close();
});

test('variant files are immutable: fetched once by name, never with ?v=', async () => {
  const state = {};
  const storage = memoryStorage();
  const kw = make(state, storage);
  await kw.stickers.variants('bongkkori-01-02');
  await kw.stickers.variants('bongkkori-01-02');
  const variantCalls = state.log.filter((p) => p.startsWith('/data/variants/'));
  assert.equal(variantCalls.length, 2);
  assert.ok(variantCalls.every((p) => !p.includes('?')));
  kw.close();
  const offline = { offline: true };
  const again = make(offline, storage);
  assert.equal((await again.stickers.variants('bongkkori-01-02')).length, 3);
  again.close();
});

const W = JSON.stringify({ v: 1, stickers: [], packs: [], variants: ['v_alice_wave'] });
const h16 = (t) => createHash('sha256').update(t).digest('hex').slice(0, 16);
test('a withdrawn variant is never offered; plain drawing does not load variant data', async () => {
  const state = {};
  const kw = make(state);
  await kw.stickers.get('aengkol-01-01');
  assert.ok(!state.log.some((p) => p.startsWith('/data/variants/')));
  state.overrides = {
    '/data/version.json': JSON.stringify({ ...version, withdrawn: h16(W) }),
    '/data/withdrawn.json': W,
  };
  await kw.refresh();
  assert.equal(await kw.stickers.resolveVariant('bongkkori-01-02'), 'v_bob_hop');
  assert.equal(await kw.stickers.resolveVariant('bongkkori-01-02', { animate: 'v_alice_wave' }), null);
  kw.close();
});

test('offline first run: no variants, still picture (null), no throw', async () => {
  const kw = make({ offline: true });
  assert.equal(await kw.stickers.resolveVariant('bongkkori-01-02'), null);
  kw.close();
});
