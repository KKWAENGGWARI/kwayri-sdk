import { test, after } from 'node:test';
import assert from 'node:assert/strict';
import React, { act, createElement as h } from 'react';
import TestRenderer from 'react-test-renderer';
import { ORIGIN, fixtureFetch, memoryStorage, tick } from '../helpers.mjs';

globalThis.IS_REACT_ACT_ENVIRONMENT = true;
const { createKwayri } = await import('../../dist/native.js');
const { KwayriProvider, KwayriSticker, KwayriPicker, KwayriVariantPicker } = await import('@kwayri/stickers/react-native');

const client = createKwayri({ lang: 'ko', origin: ORIGIN, watch: false, cache: { storage: memoryStorage() }, fetch: fixtureFetch() });
after(() => client.close());

async function render(element) {
  let renderer;
  await act(async () => { renderer = TestRenderer.create(h(KwayriProvider, { client }, element)); });
  return renderer;
}
async function settle(check) {
  for (let i = 0; i < 60; i += 1) {
    await act(async () => { await tick(10); });
    if (check()) return;
  }
  assert.fail('condition not reached');
}
const images = (r) => r.root.findAll((n) => n.type === 'Image');

test('KwayriSticker draws an Image sized for the screen scale', async () => {
  const r = await render(h(KwayriSticker, { id: 'aengkol-01-01', size: 64 }));
  await settle(() => images(r).length === 1);
  const img = images(r)[0];
  assert.match(img.props.source.uri, /kwayri-aengkol-01-01\.s\./); // 64 × 2 = 128 → 180 thumb
  assert.equal(img.props.accessibilityLabel, '신난다!');
  r.unmount();
});

test('animate="best" plays the motion; press + repeat 1 restarts with a new key', async () => {
  const r = await render(h(KwayriSticker, { id: 'bongkkori-01-02', animate: 'best' }));
  await settle(() => /alice-wave\.m/.test(images(r)[0]?.props.source.uri || ''));
  r.unmount();
  const p = await render(h(KwayriSticker, { id: 'bongkkori-01-02', animate: 'v_alice_wave', trigger: 'press', repeat: 1 }));
  await settle(() => /alice-wave\.p/.test(images(p)[0]?.props.source.uri || ''));
  const press = () => act(async () => { p.root.findByType('Pressable').props.onPress(); });
  await press();
  await settle(() => /alice-wave\.o/.test(images(p)[0].props.source.uri));
  assert.equal(images(p)[0].props.testID, 'kwayri-sticker-playing');
  p.unmount();
});

test('withdrawn or unknown stickers leave an empty box', async () => {
  const r = await render(h(KwayriSticker, { id: 'aengkol-01-99', size: 40 }));
  await settle(() => r.root.findAll((n) => n.type === 'View' && n.props.testID === 'kwayri-sticker-error').length === 1);
  r.unmount();
});

test('KwayriPicker: Korean text, tabs, search and select', async () => {
  let chosen = null;
  const r = await render(h(KwayriPicker, { onSelect: (a) => { chosen = a; } }));
  await settle(() => r.root.findAll((n) => n.props.testID?.startsWith?.('kwayri-tab-') && n.type === 'Pressable').length === 3);
  const input = r.root.find((n) => n.props.testID === 'kwayri-search' && n.type === 'TextInput');
  assert.equal(input.props.placeholder, '어떤 마음을 보낼까요?');
  await act(async () => { input.props.onChangeText('사랑'); });
  await settle(() => r.root.findAll((n) => n.type === 'Pressable' && n.props.testID?.startsWith?.('kwayri-tile-')).length === 5);
  await act(async () => { r.root.find((n) => n.type === 'Pressable' && n.props.testID === 'kwayri-tile-jureunat-01-01').props.onPress(); });
  await settle(() => chosen);
  assert.equal(chosen.id, 'jureunat-01-01');
  assert.equal(chosen.lang, 'ko');
  const credit = r.root.find((n) => n.type === 'Text' && n.props.accessibilityRole === 'link');
  assert.equal(credit.props.children, 'AI sticker by Kwayri');
  r.unmount();
});

test('KwayriVariantPicker reports { stickerId, variantId } and follows S2/R50', async () => {
  let choice;
  const r = await render(h(KwayriVariantPicker, { id: 'bongkkori-01-02', onSelect: (c) => { choice = c; } }));
  await settle(() => r.root.findAll((n) => n.type === 'Pressable').length === 4);
  const cells = r.root.findAll((n) => n.type === 'Pressable');
  assert.equal(cells[0].props.accessibilityLabel, '정지');
  assert.equal(cells[1].props.accessibilityLabel, '@alice의 동작');
  assert.equal(cells[3].props.accessibilityLabel, 'Kwayri의 동작');
  await act(async () => { cells[3].props.onPress(); });
  assert.deepEqual(choice, { stickerId: 'bongkkori-01-02', variantId: 'k-bongkkori-01-02' });
  // R50: switching to an unknown sticker clears stale cells immediately.
  await act(async () => { r.update(h(KwayriProvider, { client }, h(KwayriVariantPicker, { id: 'missing-01-99', onSelect: (c) => { choice = c; } }))); });
  await settle(() => r.root.findAll((n) => n.type === 'Pressable').length === 0);
  r.unmount();

  // R53: anonymous contributor never leaks creatorId in RN VariantPicker.
  const anonClient = {
    lang: 'ko',
    subscribe: () => () => {},
    draw: (id) => client.draw(id),
    stickers: {
      variants: async () => [{
        id: 'v_anon',
        stickerId: 'bongkkori-01-02',
        creatorId: 'cr_hidden123',
        creator: { id: 'cr_hidden123', handle: null, name: null },
        files: { motion: { url: `${ORIGIN}/media/variants/x.webp`, w: 360, h: 360, format: 'webp', preset: 'motion' }, once: null, sheet: null, poster: null },
      }],
    },
  };
  let ar;
  await act(async () => { ar = TestRenderer.create(h(KwayriProvider, { client: anonClient }, h(KwayriVariantPicker, { id: 'bongkkori-01-02', onSelect: () => {} }))); });
  await settle(() => ar.root.findAll((n) => n.type === 'Pressable').length === 2);
  const anonCell = ar.root.findAll((n) => n.type === 'Pressable')[1];
  assert.equal(anonCell.props.accessibilityLabel, 'Kwayri 애니메이터의 동작');
  assert.ok(!anonCell.props.accessibilityLabel.includes('cr_hidden123'));
  ar.unmount();
});

test('RN KwayriPicker offline -> retry recovers immediately (R49/S3)', async () => {
  let now = 1_000_000;
  const state = { offline: true };
  const c = createKwayri({ lang: 'ko', origin: ORIGIN, watch: false, cache: { storage: memoryStorage() }, fetch: fixtureFetch(state), now: () => now });
  let r;
  try {
    await act(async () => { r = TestRenderer.create(h(KwayriProvider, { client: c }, h(KwayriPicker, { onSelect: () => {} }))); });
    await settle(() => r.root.findAll((n) => n.type === 'Text' && n.props.children === '다시 시도').length === 1);
    const retryBtn = r.root.findAll((n) => n.type === 'Pressable').find((p) => p.findAll((t) => t.type === 'Text' && t.props.children === '다시 시도').length === 1);
    state.offline = false;
    now += 500;
    await act(async () => { retryBtn.props.onPress(); });
    await settle(() => r.root.findAll((n) => n.type === 'Pressable' && n.props.testID?.startsWith?.('kwayri-tile-')).length > 0);
  } finally {
    r?.unmount();
    c.close();
  }
});

test('RN KwayriPicker: lang prop switches catalog+search+text (S1), horizontal FlatList tabs (R55) and no clock on coverless pack (R57b)', async () => {
  // Base client is Korean; picker with lang="en" must use English placeholder, chips and search.
  const r = await render(h(KwayriPicker, { lang: 'en', onSelect: () => {} }));
  await settle(() => r.root.findAll((n) => n.props.testID?.startsWith?.('kwayri-tab-') && n.type === 'Pressable').length === 3);
  const input = r.root.find((n) => n.props.testID === 'kwayri-search' && n.type === 'TextInput');
  assert.equal(input.props.placeholder, 'What do you want to say?');
  const horizontalLists = r.root.findAll((n) => n.type === 'FlatList' && n.props.horizontal === true);
  assert.equal(horizontalLists.length, 1);
  await act(async () => { input.props.onChangeText('love'); });
  await settle(() => r.root.findAll((n) => n.type === 'Pressable' && n.props.testID?.startsWith?.('kwayri-tile-')).length === 7);
  r.unmount();

  // Coverless pack tab must not render a clock icon (only recent tab gets Clock).
  const mockClient = {
    ...client,
    lang: 'en',
    subscribe: () => () => {},
    stickers: {
      ...client.stickers,
      collections: async () => [{ id: 'nocover-01', name: 'No Cover', cover: null, count: 1, animated: false, publishedAt: null }],
      collection: async () => ({ id: 'nocover-01', name: 'No Cover', cover: null, count: 1, animated: false, publishedAt: null, items: [] }),
      emotions: async () => [],
      recent: async () => [],
    },
  };
  let r2;
  await act(async () => { r2 = TestRenderer.create(h(KwayriProvider, { client: mockClient }, h(KwayriPicker, { onSelect: () => {} }))); });
  await settle(() => r2.root.findAll((n) => n.props.testID === 'kwayri-tab-nocover-01' && n.type === 'Pressable').length === 1);
  const tab = r2.root.find((n) => n.props.testID === 'kwayri-tab-nocover-01' && n.type === 'Pressable');
  assert.equal(tab.children.length, 0);
  r2.unmount();
});

test('RN telemetry: pick, variant_pick, copy, save, render and background flush as native_sdk', async () => {
  const { AppState } = await import('react-native');
  const fixture = fixtureFetch();
  const ticketBodies = [];
  const batchBodies = [];
  let seq = 0;
  const mockFetch = async (url, init = {}) => {
    if (String(url).endsWith('/v1/popularity/tickets')) {
      ticketBodies.push(JSON.parse(init.body));
      seq += 1;
      return new Response(JSON.stringify({ v: 1, ticket: `rn-tk-${seq}`, exp: 2_000_000_000 }), { status: 200, headers: { 'content-type': 'application/json' } });
    }
    if (String(url).endsWith('/v1/popularity/batches')) {
      batchBodies.push(JSON.parse(init.body));
      return new Response(null, { status: 204 });
    }
    return fixture(url, init);
  };

  const rnClient = createKwayri({
    lang: 'ko',
    origin: ORIGIN,
    watch: false,
    cache: { storage: memoryStorage() },
    fetch: mockFetch,
    now: () => 1_700_000_000_000,
    telemetry: { enabled: true, project: 'com.example.chat' },
  });

  try {
    // 1) Picker -> pick
    let renderer;
    await act(async () => {
      renderer = TestRenderer.create(h(KwayriProvider, { client: rnClient }, h(KwayriPicker, { onSelect: () => {} })));
    });
    await settle(() => renderer.root.findAll((n) => n.type === 'Pressable' && n.props.testID?.startsWith?.('kwayri-tile-')).length > 0);
    await act(async () => {
      renderer.root.find((n) => n.type === 'Pressable' && n.props.testID === 'kwayri-tile-aengkol-01-01').props.onPress();
    });
    renderer.unmount();

    // 2) VariantPicker -> variant_pick
    await act(async () => {
      renderer = TestRenderer.create(h(KwayriProvider, { client: rnClient }, h(KwayriVariantPicker, { id: 'bongkkori-01-02', onSelect: () => {} })));
    });
    await settle(() => renderer.root.findAll((n) => n.type === 'Pressable').length === 4);
    await act(async () => {
      renderer.root.findAll((n) => n.type === 'Pressable')[1].props.onPress();
    });
    renderer.unmount();

    // 3) Host explicit copy + save
    assert.equal(rnClient.signal('copy', { stickerId: 'aengkol-01-01' }), true);
    assert.equal(rnClient.signal('save', { stickerId: 'aengkol-01-01', variantId: 'v_bob_spin' }), true);

    // Wait for prefetched ticket to settle before background transition
    await settle(() => ticketBodies.length >= 1);
    assert.deepEqual(ticketBodies[0], { source: 'native_sdk', project: 'com.example.chat' });

    // Background transition flushes queued rows using the prefetched ticket
    AppState.__setState('background');
    await settle(() => batchBodies.length === 1);
    AppState.__setState('active');

    assert.equal(batchBodies[0].v, 1);
    assert.equal(batchBodies[0].ticket, 'rn-tk-1');
    assert.deepEqual(batchBodies[0].rows, [
      ['aengkol-01-01', 0, 'aengkol-01', 'ko', 'pick', 1],
      ['bongkkori-01-02', 'v_alice_wave', 'bongkkori-01', 'ko', 'variant_pick', 1],
      ['aengkol-01-01', 0, 'aengkol-01', 'ko', 'copy', 1],
      ['aengkol-01-01', 'v_bob_spin', 'aengkol-01', 'ko', 'save', 1],
    ]);
  } finally {
    AppState.__setState('active');
    rnClient.close();
  }
});
