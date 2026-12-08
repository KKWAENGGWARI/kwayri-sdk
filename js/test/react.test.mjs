import { test, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { JSDOM } from 'jsdom';
import { ORIGIN, fixtureFetch, memoryStorage, tick } from './helpers.mjs';

const dom = new JSDOM('<!doctype html><html><head></head><body></body></html>', { pretendToBeVisual: true });
for (const key of ['window', 'document', 'navigator', 'HTMLElement', 'Node', 'Event', 'InputEvent', 'MouseEvent', 'PointerEvent', 'getComputedStyle']) {
  if (dom.window[key]) Object.defineProperty(globalThis, key, { value: dom.window[key], configurable: true, writable: true });
}
globalThis.IS_REACT_ACT_ENVIRONMENT = true;

const React = await import('react');
const { act } = React;
const { createRoot } = await import('react-dom/client');
const { createKwayri } = await import('@kwayri/stickers');
const { KwayriProvider, KwayriSticker, KwayriPicker, KwayriVariantPicker, useStickerSearch } = await import('@kwayri/stickers/react');
const h = React.createElement;
const { createHash } = await import('node:crypto');
// Contributor files are content-addressed (media/variants/<sha256>.webp); the fixtures hash these names.
const file = (name) => createHash('sha256').update(name).digest('hex');
const AW = { m: file('alice-wave.m'), o: file('alice-wave.o'), p: file('alice-wave.p') };

let client;
before(() => { client = createKwayri({ lang: 'en', origin: ORIGIN, watch: false, cache: { storage: memoryStorage() }, fetch: fixtureFetch() }); });
after(() => client.close());

async function render(element) {
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  await act(async () => { root.render(h(KwayriProvider, { client }, element)); });
  return { host, root, unmount: () => act(async () => root.unmount()) };
}
async function settle(check, tries = 50) {
  for (let i = 0; i < tries; i += 1) {
    await act(async () => { await tick(10); });
    if (check()) return;
  }
  assert.fail('condition not reached');
}

test('KwayriSticker draws the right file for its size with a localized alt', async () => {
  const { host, unmount } = await render(h(KwayriSticker, { id: 'aengkol-01-01', size: 64 }));
  await settle(() => host.querySelector('img'));
  const img = host.querySelector('img');
  assert.match(img.src, /kwayri-aengkol-01-01\.s\./);
  assert.equal(img.alt, 'Woohoo!');
  assert.equal(img.width, 64);
  await unmount();
});

test('animate="best" plays the most popular motion; id alone stays still', async () => {
  const a = await render(h(KwayriSticker, { id: 'bongkkori-01-02', animate: 'best' }));
  await settle(() => a.host.querySelector('img')?.dataset.kwayriVariant === 'v_alice_wave' && new RegExp(AW.m).test(a.host.querySelector('img').src));
  await a.unmount();
  const b = await render(h(KwayriSticker, { id: 'bongkkori-01-02' }));
  await settle(() => b.host.querySelector('img'));
  assert.equal(b.host.querySelector('img').dataset.kwayriVariant, undefined);
  assert.doesNotMatch(b.host.querySelector('img').src, /\.m\./);
  await b.unmount();
});

test('trigger="press" repeat={1}: poster first, play-once file on each press', async () => {
  const { host, unmount } = await render(h(KwayriSticker, { id: 'bongkkori-01-02', animate: 'v_alice_wave', trigger: 'press', repeat: 1 }));
  await settle(() => new RegExp(AW.p).test(host.querySelector('img')?.src || ''));
  await act(async () => { host.querySelector('img').dispatchEvent(new MouseEvent('click', { bubbles: true })); });
  await settle(() => new RegExp(AW.o).test(host.querySelector('img').src));
  const first = host.querySelector('img').src;
  await act(async () => { host.querySelector('img').dispatchEvent(new MouseEvent('click', { bubbles: true })); });
  await settle(() => host.querySelector('img').src !== first && new RegExp(AW.o).test(host.querySelector('img').src));
  await unmount();
});

test('by limits the choice to one creator; a missing variant draws the still picture', async () => {
  const a = await render(h(KwayriSticker, { id: 'bongkkori-01-02', animate: 'best', by: 'u_bob' }));
  await settle(() => a.host.querySelector('img')?.dataset.kwayriVariant === 'v_bob_hop');
  await a.unmount();
  const b = await render(h(KwayriSticker, { id: 'bongkkori-01-02', animate: 'v_removed' }));
  await settle(() => b.host.querySelector('img'));
  await act(async () => { await tick(30); });
  assert.equal(b.host.querySelector('img').dataset.kwayriVariant, undefined);
  await b.unmount();
});

test('KwayriPicker: tabs, search, select returns a full Asset', async () => {
  let chosen = null;
  const { host, unmount } = await render(h(KwayriPicker, { onSelect: (a) => { chosen = a; } }));
  await settle(() => host.querySelectorAll('.kw-tab').length === 3 && host.querySelectorAll('.kw-tile img').length > 0);
  assert.equal(host.querySelector('input').placeholder, 'What do you want to say?');
  assert.equal(host.querySelector('.kw-credit').textContent, 'AI sticker by Kwayri');
  const input = host.querySelector('input');
  await act(async () => { input.value = 'love'; input.dispatchEvent(new InputEvent('input', { bubbles: true })); });
  await settle(() => host.querySelector('.kw-tabs').hidden && host.querySelectorAll('.kw-tile').length === 7);
  await act(async () => { host.querySelector('.kw-tile').click(); });
  await settle(() => chosen);
  assert.equal(chosen.id, 'jureunat-01-01');
  assert.ok(chosen.usage !== undefined && chosen.files.length > 2);
  assert.deepEqual(await client.stickers.recent(), ['jureunat-01-01']);
  await act(async () => { input.value = 'zzzzqqq'; input.dispatchEvent(new InputEvent('input', { bubbles: true })); });
  await settle(() => host.querySelector('.kw-note b')?.textContent === 'No stickers for “zzzzqqq” yet');
  await unmount();
});

test('KwayriVariantPicker offers still + each motion and reports the choice', async () => {
  let choice = null;
  const { host, unmount } = await render(h(KwayriVariantPicker, { id: 'bongkkori-01-02', onSelect: (c) => { choice = c; } }));
  await settle(() => host.querySelectorAll('.kw-variant').length === 4);
  const cells = [...host.querySelectorAll('.kw-variant')];
  assert.equal(cells[0].getAttribute('aria-label'), 'Still');
  assert.equal(cells[1].getAttribute('aria-label'), 'Animation by @alice');
  await act(async () => { cells[2].click(); });
  assert.deepEqual(choice, { stickerId: 'bongkkori-01-02', variantId: 'v_bob_hop' });
  assert.equal(cells[2].getAttribute('aria-pressed'), 'true');
  await act(async () => { cells[0].click(); });
  assert.deepEqual(choice, { stickerId: 'bongkkori-01-02', variantId: null });
  await unmount();
});

test('useStickerSearch', async () => {
  let state;
  function Probe() { state = useStickerSearch('hug'); return null; }
  const { unmount } = await render(h(Probe));
  await settle(() => state.status === 'ready');
  assert.ok(state.results.length > 0);
  await unmount();
});

test('KwayriPicker lang="ko" under English client uses Korean chips and search, and tab click reuses DOM nodes (S1/R46/R55)', async () => {
  const { host, unmount } = await render(h(KwayriPicker, { lang: 'ko', onSelect: () => {} }));
  await settle(() => host.querySelectorAll('.kw-tab').length >= 3 && host.querySelectorAll('.kw-chip').length > 1);
  assert.equal(host.querySelector('input').placeholder, '어떤 마음을 보낼까요?');
  const chips = [...host.querySelectorAll('.kw-chip')].map((c) => c.textContent);
  assert.equal(chips[0], '전체');
  assert.ok(chips.some((c) => /[가-힣]/.test(c)), chips.join(', '));

  // R55: clicking a tab updates aria-selected without recreating tab DOM buttons.
  const tabsBefore = [...host.querySelectorAll('.kw-tab')];
  await act(async () => { tabsBefore[1].click(); });
  await settle(() => tabsBefore[1].getAttribute('aria-selected') === 'true');
  const tabsAfter = [...host.querySelectorAll('.kw-tab')];
  assert.equal(tabsBefore[0], tabsAfter[0]);
  assert.equal(tabsBefore[1], tabsAfter[1]);

  // Search Korean in English provider
  const input = host.querySelector('input');
  await act(async () => { input.value = '사랑해'; input.dispatchEvent(new InputEvent('input', { bubbles: true })); });
  await settle(() => host.querySelectorAll('.kw-tile').length > 0);
  await unmount();
});

test('KwayriSticker: id switch clears old img, keyboard Enter/Space toggles, touch hover toggles, Retina fetches once (R47/R54/R56/R52e)', async () => {
  // 1) id switch clears old img immediately + useSticker(null) resets state.
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  await act(async () => { root.render(h(KwayriProvider, { client }, h(KwayriSticker, { id: 'aengkol-01-01', size: 64 }))); });
  await settle(() => host.querySelector('img')?.alt === 'Woohoo!');
  await act(async () => { root.render(h(KwayriProvider, { client }, h(KwayriSticker, { id: 'missing-01-99', size: 64 }))); });
  assert.equal(host.querySelector('img'), null);
  await settle(() => host.querySelector('span[data-kwayri-state="error"]'));
  await act(async () => { root.render(h(KwayriProvider, { client }, h(KwayriSticker, { id: null, size: 64 }))); });
  assert.equal(host.querySelector('img'), null);
  await act(async () => { root.unmount(); });

  // 2) Keyboard accessibility (R54) + hover ignores touch pointerenter/leave (R47c).
  const k = await render(h(KwayriSticker, { id: 'bongkkori-01-02', animate: 'v_alice_wave', trigger: 'hover' }));
  await settle(() => k.host.querySelector('img')?.getAttribute('role') === 'button');
  const img = k.host.querySelector('img');
  assert.equal(img.tabIndex, 0);
  assert.equal(img.getAttribute('aria-pressed'), 'false');
  await act(async () => { img.dispatchEvent(new dom.window.KeyboardEvent('keydown', { key: 'Enter', bubbles: true })); });
  await settle(() => k.host.querySelector('img')?.getAttribute('aria-pressed') === 'true');
  // Touch pointerleave must NOT stop playback.
  const touchLeave = new dom.window.Event('pointerleave', { bubbles: true });
  Object.defineProperty(touchLeave, 'pointerType', { value: 'touch' });
  await act(async () => { k.host.querySelector('img').dispatchEvent(touchLeave); });
  await act(async () => { await tick(20); });
  assert.equal(k.host.querySelector('img')?.getAttribute('aria-pressed'), 'true');
  // Space toggles off.
  await act(async () => { k.host.querySelector('img').dispatchEvent(new dom.window.KeyboardEvent('keydown', { key: ' ', bubbles: true })); });
  await settle(() => k.host.querySelector('img')?.getAttribute('aria-pressed') === 'false');
  await k.unmount();

  // 3) Retina (dpr=2, size=96): fetches ONLY original (360), never thumb (180) (R56).
  const prevDpr = Object.getOwnPropertyDescriptor(window, 'devicePixelRatio');
  Object.defineProperty(window, 'devicePixelRatio', { value: 2, configurable: true });
  const requested = [];
  const baseImage = client.image.bind(client);
  const spyClient = Object.assign(Object.create(client), {
    image: (u, o) => { requested.push(u); return baseImage(u, o); },
    peekImage: () => undefined,
  });
  const rHost = document.createElement('div');
  document.body.append(rHost);
  const rRoot = createRoot(rHost);
  try {
    await act(async () => { rRoot.render(h(KwayriProvider, { client: spyClient }, h(KwayriSticker, { id: 'aengkol-01-01', size: 96 }))); });
    await settle(() => rHost.querySelector('img'));
    assert.equal(requested.length, 1);
    assert.doesNotMatch(requested[0], /\.s\./);
  } finally {
    await act(async () => { rRoot.unmount(); });
    if (prevDpr) Object.defineProperty(window, 'devicePixelRatio', prevDpr);
    else delete window.devicePixelRatio;
  }
});

test('KwayriVariantPicker clears stale cells on missing id and uses S2 labels for official/anonymous variants (R50/R53)', async () => {
  let choice = null;
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  await act(async () => { root.render(h(KwayriProvider, { client }, h(KwayriVariantPicker, { id: 'bongkkori-01-02', onSelect: (c) => { choice = c; } }))); });
  await settle(() => host.querySelectorAll('.kw-variant').length === 4);
  const cells = [...host.querySelectorAll('.kw-variant')];
  assert.equal(cells[3].getAttribute('aria-label'), 'Animation by Kwayri');
  await act(async () => { root.render(h(KwayriProvider, { client }, h(KwayriVariantPicker, { id: 'missing-01-99', onSelect: (c) => { choice = c; } }))); });
  await settle(() => host.querySelectorAll('.kw-variant').length === 0);
  assert.equal(choice, null);
  await act(async () => { root.unmount(); });

  // Anonymous contributor cell label never exposes creatorId.
  const anonClient = {
    lang: 'en',
    subscribe: () => () => {},
    draw: (id) => client.draw(id),
    image: (u) => client.image(u),
    stickers: {
      variants: async () => [{
        id: 'v_anon',
        stickerId: 'bongkkori-01-02',
        creatorId: 'cr_hidden99',
        creator: { id: 'cr_hidden99', handle: null, name: null },
        files: { motion: { url: `${ORIGIN}/media/variants/x.webp`, w: 360, h: 360, format: 'webp', preset: 'motion' }, once: null, sheet: null, poster: null },
      }],
    },
  };
  const aHost = document.createElement('div');
  document.body.append(aHost);
  const aRoot = createRoot(aHost);
  await act(async () => { aRoot.render(h(KwayriProvider, { client: anonClient }, h(KwayriVariantPicker, { id: 'bongkkori-01-02', onSelect: () => {} }))); });
  await settle(() => aHost.querySelectorAll('.kw-variant').length === 2);
  const anonCell = aHost.querySelectorAll('.kw-variant')[1];
  assert.equal(anonCell.getAttribute('aria-label'), 'Animation by a Kwayri animator');
  assert.ok(!anonCell.getAttribute('aria-label').includes('cr_hidden99'));
  await act(async () => { aRoot.unmount(); });
});

test('Picker retry recovers from offline immediately and withdrawn sticker is dropped on choose (R49/R57a)', async () => {
  let now = 1_000_000;
  const state = { offline: true };
  const c = createKwayri({ lang: 'en', origin: ORIGIN, watch: false, cache: { storage: memoryStorage() }, fetch: fixtureFetch(state), now: () => now });
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  let chosen = null;
  try {
    await act(async () => { root.render(h(KwayriProvider, { client: c }, h(KwayriPicker, { onSelect: (a) => { chosen = a; } }))); });
    await settle(() => host.querySelector('.kw-retry'));
    state.offline = false;
    now += 500; // Well within the 10s automatic retry cooldown.
    await act(async () => { host.querySelector('.kw-retry').click(); });
    await settle(() => host.querySelectorAll('.kw-tile').length > 0);

    // Withdraw the first sticker in the grid before choosing it -> must drop tile and NOT invoke onSelect.
    const firstTile = host.querySelector('.kw-tile');
    const firstTitle = firstTile.title;
    const countBefore = host.querySelectorAll('.kw-tile').length;
    const origGet = c.stickers.get;
    c.stickers.get = async () => { throw Object.assign(new Error('withdrawn'), { code: 'WITHDRAWN' }); };
    await act(async () => { firstTile.click(); });
    await settle(() => host.querySelectorAll('.kw-tile').length === countBefore - 1);
    assert.equal(chosen, null);
    assert.ok(![...host.querySelectorAll('.kw-tile')].some((b) => b.title === firstTitle));
    c.stickers.get = origGet;
  } finally {
    await act(async () => { root.unmount(); });
    c.close();
  }
});

test('KwayriPicker normalizes unitless numeric height strings (e.g. HTML height="320") to px', async () => {
  const c = createKwayri({ lang: 'en', origin: ORIGIN, watch: false, cache: { storage: memoryStorage() }, fetch: fixtureFetch({}) });
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  try {
    await act(async () => { root.render(h(KwayriProvider, { client: c }, h(KwayriPicker, { height: '320', onSelect: () => {} }))); });
    const frame = host.querySelector('.kw-picker');
    assert.equal(frame.style.getPropertyValue('--kw-height'), '320px');
    await act(async () => { root.render(h(KwayriProvider, { client: c }, h(KwayriPicker, { height: '50vh', onSelect: () => {} }))); });
    assert.equal(frame.style.getPropertyValue('--kw-height'), '50vh');
  } finally {
    await act(async () => { root.unmount(); });
    c.close();
  }
});
