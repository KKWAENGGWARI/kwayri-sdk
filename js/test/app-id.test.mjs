// Public appId registration gate (v0.3.0): dev pass-through, prod APP_ID_REQUIRED, Edge 403 fail-closed, 5xx fail-open, recovery.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { JSDOM } from 'jsdom';
import { createKwayri } from '@kwayri/stickers';
import { ORIGIN, fixtureFetch, memoryStorage, tick } from './helpers.mjs';

const APP_ID = 'kw_app_ValidTestId000000001';

test('prod (dev: false) without appId rejects with APP_ID_REQUIRED and makes zero network requests', async () => {
  const state = {};
  const kw = createKwayri({ lang: 'en', origin: ORIGIN, dev: false, cache: { storage: memoryStorage() }, fetch: fixtureFetch(state) });
  assert.equal(kw.appId, null);
  await assert.rejects(kw.stickers.get('aengkol-01-01'), (e) => e.name === 'KwayriError' && e.code === 'APP_ID_REQUIRED' && /platform\.kwayri\.ai\/console/.test(e.message));
  assert.deepEqual(state.log, []);
  kw.close();
});

test('dev (dev: true) without appId works and fetches plain /data/version.json', async () => {
  const state = {};
  const kw = createKwayri({ lang: 'en', origin: ORIGIN, dev: true, cache: { storage: memoryStorage() }, fetch: fixtureFetch(state) });
  const asset = await kw.stickers.get('aengkol-01-01');
  assert.equal(asset.id, 'aengkol-01-01');
  assert.equal(state.log[0], '/data/version.json');
  kw.close();
});

test('with appId, sends ?app=<appId> on version.json even when dev is false', async () => {
  const state = {};
  const kw = createKwayri({ appId: APP_ID, dev: false, lang: 'en', origin: ORIGIN, cache: { storage: memoryStorage() }, fetch: fixtureFetch(state) });
  assert.equal(kw.appId, APP_ID);
  const asset = await kw.stickers.get('aengkol-01-01');
  assert.equal(asset.id, 'aengkol-01-01');
  assert.equal(state.log[0], `/data/version.json?app=${APP_ID}`);
  kw.close();
});

test('Edge 403 JSON (APP_ID_INVALID / APP_SUSPENDED / APP_ORIGIN_DENIED) fails closed and recovers when restored', async () => {
  const baseFetch = fixtureFetch();
  let gateError = 'APP_ID_INVALID';
  const gatedFetch = async (url, init) => {
    const u = new URL(url);
    if (u.pathname === '/data/version.json' && gateError) {
      return new Response(JSON.stringify({ error: gateError }), { status: 403, headers: { 'content-type': 'application/json' } });
    }
    return baseFetch(url, init);
  };
  let now = 1_000_000;
  const kw = createKwayri({ appId: APP_ID, dev: false, lang: 'en', origin: ORIGIN, now: () => now, cache: { storage: memoryStorage() }, fetch: gatedFetch });
  await assert.rejects(kw.stickers.get('aengkol-01-01'), { code: 'APP_ID_INVALID' });

  // Restored -> refresh() clears authErr and loads stickers
  gateError = null;
  assert.equal(await kw.refresh(), true);
  assert.equal((await kw.stickers.get('aengkol-01-01')).id, 'aengkol-01-01');

  // Suspended later -> refresh() receives 403 APP_SUSPENDED -> subsequent reads fail closed even with cache
  gateError = 'APP_SUSPENDED';
  assert.equal(await kw.refresh(), false);
  await assert.rejects(kw.stickers.get('aengkol-01-01'), { code: 'APP_SUSPENDED' });

  // Origin denied -> distinct code surfaces
  gateError = 'APP_ORIGIN_DENIED';
  assert.equal(await kw.refresh(), false);
  await assert.rejects(kw.stickers.get('aengkol-01-01'), { code: 'APP_ORIGIN_DENIED' });

  // Restored again -> recovers cleanly
  gateError = null;
  assert.equal(await kw.refresh(), true);
  assert.equal((await kw.stickers.get('aengkol-01-01')).id, 'aengkol-01-01');
  kw.close();
});

test('5xx and network failures on refresh keep cached catalog working (Fail-Open)', async () => {
  const state = {};
  const kw = createKwayri({ appId: APP_ID, dev: false, lang: 'en', origin: ORIGIN, cache: { storage: memoryStorage() }, fetch: fixtureFetch(state) });
  assert.equal((await kw.stickers.get('aengkol-01-01')).id, 'aengkol-01-01');

  state.status = { '/data/version.json': 503 };
  assert.equal(await kw.refresh(), false);
  assert.equal((await kw.stickers.get('aengkol-01-01')).id, 'aengkol-01-01');

  state.status = {};
  state.offline = true;
  assert.equal(await kw.refresh(), false);
  assert.equal((await kw.stickers.get('aengkol-01-01')).id, 'aengkol-01-01');
  kw.close();
});

test('kwayri.clone separates clients when appId changes and shares when appId matches', () => {
  const kw = createKwayri({ appId: APP_ID, dev: false, lang: 'en', origin: ORIGIN, cache: false, fetch: fixtureFetch() });
  const same = kw[Symbol.for('kwayri.clone')]({ lang: 'ko' });
  const diff = kw[Symbol.for('kwayri.clone')]({ appId: 'kw_app_OtherTestId000000002' });
  assert.equal(same.appId, APP_ID);
  assert.equal(diff.appId, 'kw_app_OtherTestId000000002');
  kw.close();
});

test('telemetry project defaults to appId when telemetry: true', async () => {
  const ticketBodies = [];
  const baseFetch = fixtureFetch();
  const customFetch = async (url, init = {}) => {
    const u = new URL(url);
    if (u.pathname === '/v1/popularity/tickets') {
      ticketBodies.push(JSON.parse(init.body));
      return new Response(JSON.stringify({ ticket: 't1', exp: Math.floor(Date.now() / 1000) + 600 }), { status: 200, headers: { 'content-type': 'application/json' } });
    }
    if (u.pathname === '/v1/popularity/events') {
      return new Response(JSON.stringify({ ok: true }), { status: 202, headers: { 'content-type': 'application/json' } });
    }
    return baseFetch(url, init);
  };
  const kw = createKwayri({ appId: APP_ID, dev: false, lang: 'en', origin: ORIGIN, telemetry: true, cache: { storage: memoryStorage() }, fetch: customFetch });
  kw.signal('pick', { stickerId: 'aengkol-01-01', packId: 'aengkol-01' });
  await kw.telemetry.flush();
  assert.equal(ticketBodies.length, 1);
  assert.equal(ticketBodies[0].project, APP_ID);
  kw.close();
});

test('React KwayriPicker renders inline platform.kwayri.ai/console link on APP_ID_REQUIRED', async () => {
  const dom = new JSDOM('<!doctype html><html><head></head><body></body></html>', { pretendToBeVisual: true });
  for (const key of ['window', 'document', 'navigator', 'HTMLElement', 'Node', 'Event', 'InputEvent', 'MouseEvent', 'PointerEvent', 'getComputedStyle']) {
    if (dom.window[key]) Object.defineProperty(globalThis, key, { value: dom.window[key], configurable: true, writable: true });
  }
  globalThis.IS_REACT_ACT_ENVIRONMENT = true;
  const React = await import('react');
  const { act } = React;
  const { createRoot } = await import('react-dom/client');
  const { KwayriProvider, KwayriPicker } = await import('@kwayri/stickers/react');

  const client = createKwayri({ lang: 'en', origin: ORIGIN, dev: false, cache: { storage: memoryStorage() }, fetch: fixtureFetch() });
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  await act(async () => { root.render(React.createElement(KwayriProvider, { client }, React.createElement(KwayriPicker, { onSelect: () => {} }))); });
  for (let i = 0; i < 30; i += 1) {
    await act(async () => { await tick(10); });
    if (host.querySelector('.kw-note a')) break;
  }
  const link = host.querySelector('.kw-note a');
  assert.ok(link, 'expected registration link inside picker error note');
  assert.equal(link.getAttribute('href'), 'https://platform.kwayri.ai/console');
  await act(async () => root.unmount());
  client.close();
});
