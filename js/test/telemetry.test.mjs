import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { JSDOM } from 'jsdom';
import { createKwayri } from '@kwayri/stickers';
import { createTelemetry } from '../src/telemetry.js';
import { FLUSH_INTERVAL_MS, createTelemetryEngine, normalizeLang } from '../src/telemetry-core.js';
import { ORIGIN, fixtureFetch, memoryStorage, tick } from './helpers.mjs';

function jsonRes(body, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    async json() { return body; },
  };
}

function makeRecorder({ onBatch, ticketExp = () => 2_000_000_000, onTicket } = {}) {
  const calls = [];
  let ticketSeq = 0;
  const fetcher = async (url, init = {}) => {
    const body = init.body ? JSON.parse(init.body) : null;
    calls.push({ url: String(url), init, body });
    if (String(url).endsWith('/v1/popularity/tickets')) {
      ticketSeq += 1;
      if (onTicket) return onTicket(ticketSeq, body, init);
      return jsonRes({ v: 1, ticket: `tk-${ticketSeq}`, exp: ticketExp(ticketSeq) });
    }
    if (String(url).endsWith('/v1/popularity/batches')) {
      if (onBatch) return onBatch(body, init);
      return jsonRes(null, 204);
    }
    return jsonRes({ error: 'NOT_FOUND' }, 404);
  };
  return {
    calls,
    fetcher,
    tickets: () => calls.filter((c) => c.url.endsWith('/v1/popularity/tickets')),
    batches: () => calls.filter((c) => c.url.endsWith('/v1/popularity/batches')),
  };
}

test('telemetry is off by default and requires explicit opt-in', async () => {
  const rec = makeRecorder();
  const base = { origin: ORIGIN, watch: false, cache: false, fetch: rec.fetcher };

  for (const telemetry of [undefined, false, {}, { enabled: false }, { project: 'my-app' }]) {
    const kw = createKwayri({ ...base, telemetry });
    assert.equal(kw.telemetry, null);
    assert.equal(kw.signal('pick', { stickerId: 'aengkol-01-01' }), false);
    assert.equal(kw.signal('copy', { stickerId: 'aengkol-01-01' }), false);
    kw.close();
  }
  await tick(20);
  assert.equal(rec.tickets().length, 0);
  assert.equal(rec.batches().length, 0);

  // Direct createTelemetry returns null when not enabled.
  assert.equal(createTelemetry({ origin: ORIGIN, lang: 'ko' }, {}), null);
  assert.equal(createTelemetry({ origin: ORIGIN, lang: 'ko' }, { telemetry: false }), null);
  assert.equal(createTelemetry({ origin: ORIGIN, lang: 'ko' }, { telemetry: { enabled: false } }), null);
});

test('telemetry: opt-in boolean and object options, wire contract, headers, and CJS compatibility', async () => {
  const rec = makeRecorder();
  const kw = createKwayri({
    lang: 'ko',
    origin: ORIGIN,
    watch: false,
    cache: false,
    fetch: rec.fetcher,
    now: () => 1_700_000_000_000,
    telemetry: { enabled: true, project: 'example-web', endpoint: 'https://collect.test/' },
  });

  assert.ok(kw.telemetry);
  assert.equal(kw.signal('pick', { stickerId: 'aengkol-01-01' }), true);
  assert.equal(kw.signal('copy', { id: 'aengkol-01-01', n: 2 }), true);
  assert.equal(kw.signal('copy', { id: 'aengkol-01-01', n: 5 }), true); // capped at 3
  assert.equal(kw.signal('save', { stickerId: 'bongkkori-01-02', collection: 'bongkkori-01', variantId: 'v_alice_wave' }), true);
  assert.equal(kw.signal('variant_pick', { stickerId: 'bongkkori-01-02', variantId: 'v_bob_hop', lang: 'zh-TW' }), true);

  assert.equal(await kw.telemetry.flush(), true);
  kw.close();

  assert.equal(rec.tickets().length, 1);
  assert.equal(rec.tickets()[0].url, 'https://collect.test/v1/popularity/tickets');
  assert.deepEqual(rec.tickets()[0].body, { source: 'web_sdk', project: 'example-web' });
  assert.equal(rec.tickets()[0].init.credentials, 'omit');
  assert.equal(rec.tickets()[0].init.referrerPolicy, 'no-referrer');

  assert.equal(rec.batches().length, 1);
  const b = rec.batches()[0];
  assert.equal(b.url, 'https://collect.test/v1/popularity/batches');
  assert.equal(b.init.credentials, 'omit');
  assert.equal(b.init.referrerPolicy, 'no-referrer');
  assert.equal(b.body.v, 1);
  assert.equal(b.body.ticket, 'tk-1');
  assert.deepEqual(b.body.rows, [
    ['aengkol-01-01', 0, 'aengkol-01', 'ko', 'pick', 1],
    ['aengkol-01-01', 0, 'aengkol-01', 'ko', 'copy', 3],
    ['bongkkori-01-02', 'v_alice_wave', 'bongkkori-01', 'ko', 'save', 1],
    ['bongkkori-01-02', 'v_bob_hop', 'bongkkori-01', 'zh-Hant', 'variant_pick', 1],
  ]);

  // CJS bundle loads the lazy telemetry module cleanly as well.
  const req = createRequire(import.meta.url);
  const cjs = req('../dist/node.cjs');
  const rec2 = makeRecorder();
  const cjsClient = cjs.createKwayri({
    lang: 'en',
    origin: ORIGIN,
    watch: false,
    cache: false,
    fetch: rec2.fetcher,
    now: () => 1_700_000_000_000,
    telemetry: true,
  });
  assert.equal(cjsClient.signal('copy', { stickerId: 'aengkol-01-01' }), true);
  assert.equal(await cjsClient.telemetry.flush(), true);
  cjsClient.close();
  assert.equal(rec2.batches().length, 1);
  assert.deepEqual(rec2.batches()[0].body.rows, [['aengkol-01-01', 0, 'aengkol-01', 'en', 'copy', 1]]);
});

test('telemetry: Node ignores render; same-tick pick + variant_pick keeps only variant_pick; invalid signals rejected', async () => {
  assert.equal(FLUSH_INTERVAL_MS, 120_000);
  assert.equal(normalizeLang('pt-PT'), 'pt-BR');
  assert.equal(normalizeLang('in-ID'), 'id');
  assert.equal(normalizeLang('in'), 'id');
  assert.equal(normalizeLang('sv-SE'), 'und');

  const rec = makeRecorder();
  const tel = createTelemetry(
    { origin: ORIGIN, lang: 'en' },
    { telemetry: { enabled: true, fetch: rec.fetcher, now: () => 1_700_000_000_000 } },
  );

  // Node environment (no window / document) must ignore render.
  assert.equal(tel.record('render', { stickerId: 'aengkol-01-01' }), false);

  // Wait for lazy module to load so synchronous validation results are directly from the engine.
  await tick(20);
  assert.equal(tel.record('render', { stickerId: 'aengkol-01-01' }), false);
  assert.equal(tel.record('api_ok', { stickerId: 'aengkol-01-01' }), false);
  assert.equal(tel.record('view', { stickerId: 'aengkol-01-01' }), false);
  assert.equal(tel.record('zip', { packId: 'aengkol-01' }), false);
  assert.equal(tel.record('variant_pick', { stickerId: 'aengkol-01-01' }), false);
  assert.equal(tel.record('variant_pick', { stickerId: 'aengkol-01-01', variantId: 0 }), false);

  // Legacy 'select' alias normalizes based on variantId.
  assert.equal(tel.record('select', { stickerId: 'jureunat-01-01' }), true);
  assert.equal(tel.record('select', { stickerId: 'jureunat-01-02', variantId: 'v_spin' }), true);

  // pick with a non-zero variantId upgrades to variant_pick.
  assert.equal(tel.record('pick', { stickerId: 'bongkkori-01-01', variantId: 'v_hop' }), true);

  // Same-tick pick followed by variant_pick for the same sticker keeps only variant_pick.
  assert.equal(tel.record('pick', { stickerId: 'aengkol-01-01' }), true);
  assert.equal(tel.record('variant_pick', { stickerId: 'aengkol-01-01', variantId: 'v_alice_wave' }), true);

  // Same-tick variant_pick followed by pick keeps only variant_pick.
  assert.equal(tel.record('variant_pick', { stickerId: 'aengkol-01-02', variantId: 'v_bob_hop' }), true);
  assert.equal(tel.record('pick', { stickerId: 'aengkol-01-02' }), false);

  assert.equal(await tel.flush(), true);
  tel.close();

  assert.equal(rec.batches().length, 1);
  assert.deepEqual(rec.batches()[0].body.rows, [
    ['jureunat-01-01', 0, 'jureunat-01', 'en', 'pick', 1],
    ['jureunat-01-02', 'v_spin', 'jureunat-01', 'en', 'variant_pick', 1],
    ['bongkkori-01-01', 'v_hop', 'bongkkori-01', 'en', 'variant_pick', 1],
    ['aengkol-01-01', 'v_alice_wave', 'aengkol-01', 'en', 'variant_pick', 1],
    ['aengkol-01-02', 'v_bob_hop', 'aengkol-01', 'en', 'variant_pick', 1],
  ]);
});

test('telemetry: disabling or closing immediately drops pending rows and stops ticket issuance', async () => {
  let resolveTicket;
  const rec = makeRecorder({
    onTicket: () => new Promise((resolve) => { resolveTicket = resolve; }),
  });

  const kw = createKwayri({
    lang: 'ko',
    origin: ORIGIN,
    watch: false,
    cache: false,
    fetch: rec.fetcher,
    now: () => 1_700_000_000_000,
    telemetry: true,
  });

  assert.equal(kw.signal('copy', { stickerId: 'aengkol-01-01' }), true);
  await tick(20);
  assert.equal(rec.tickets().length, 1);

  // Disable while ticket request is still in flight.
  kw.telemetry.setEnabled(false);
  resolveTicket(jsonRes({ v: 1, ticket: 'stale-tk', exp: 2_000_000_000 }));
  await tick(20);

  // Disabled state ignores records and flushes nothing.
  assert.equal(kw.signal('copy', { stickerId: 'aengkol-01-02' }), false);
  assert.equal(await kw.telemetry.flush(), false);
  assert.equal(rec.batches().length, 0);

  // Re-enabling starts clean: dropped rows are gone and the discarded in-flight ticket is not reused.
  let nextSeq = 0;
  const rec2 = makeRecorder({
    onTicket: () => {
      nextSeq += 1;
      return jsonRes({ v: 1, ticket: `fresh-${nextSeq}`, exp: 2_000_000_000 });
    },
  });
  const eng = createTelemetryEngine({
    baseUrl: ORIGIN,
    source: 'web_sdk',
    fetcher: rec2.fetcher,
    now: () => 1_700_000_000_000,
    getLang: () => 'ko',
    attachLifecycle: false,
  });
  eng.record('copy', { stickerId: 'aengkol-01-01' });
  await tick(10);
  eng.setEnabled(false);
  assert.equal(eng.pendingSize(), 0);
  eng.setEnabled(true);
  assert.equal(eng.pendingSize(), 0);
  eng.record('save', { stickerId: 'aengkol-01-03' });
  assert.equal(await eng.flush(), true);
  assert.equal(rec2.batches()[0].body.ticket, 'fresh-2');
  assert.deepEqual(rec2.batches()[0].body.rows, [['aengkol-01-03', 0, 'aengkol-01', 'ko', 'save', 1]]);

  // close() clears pending and blocks any future activity.
  eng.record('copy', { stickerId: 'aengkol-01-04' });
  eng.close();
  assert.equal(eng.pendingSize(), 0);
  eng.setEnabled(true);
  assert.equal(eng.record('copy', { stickerId: 'aengkol-01-05' }), false);
  assert.equal(await eng.flush(), false);
  assert.equal(rec2.batches().length, 1);

  kw.close();
});

test('telemetry: batching triggers at 20 rows, interval timer, and visibilitychange/pagehide keepalive', async () => {
  // 1) 20 rows trigger immediate batch flush.
  const rec20 = makeRecorder();
  const eng20 = createTelemetryEngine({
    baseUrl: ORIGIN,
    source: 'web_sdk',
    fetcher: rec20.fetcher,
    now: () => 1_700_000_000_000,
    getLang: () => 'en',
    intervalMs: 120_000,
    maxRows: 20,
    attachLifecycle: false,
  });
  for (let i = 1; i <= 20; i += 1) {
    eng20.record('copy', { stickerId: `pack-${String(i).padStart(2, '0')}`, packId: 'pack' });
  }
  await tick(30);
  assert.equal(rec20.batches().length, 1);
  assert.equal(rec20.batches()[0].body.rows.length, 20);
  eng20.close();

  // 2) Interval timer flushes pending rows automatically.
  const recTimer = makeRecorder();
  const engTimer = createTelemetryEngine({
    baseUrl: ORIGIN,
    source: 'web_sdk',
    fetcher: recTimer.fetcher,
    now: () => 1_700_000_000_000,
    getLang: () => 'ja',
    intervalMs: 40,
    attachLifecycle: false,
  });
  engTimer.record('save', { stickerId: 'aengkol-01-01' });
  await tick(90);
  assert.equal(recTimer.batches().length, 1);
  assert.deepEqual(recTimer.batches()[0].body.rows, [['aengkol-01-01', 0, 'aengkol-01', 'ja', 'save', 1]]);
  engTimer.close();

  // 3) Browser visibilitychange -> hidden and pagehide send with keepalive:true without waiting/retrying.
  const dom = new JSDOM('<!doctype html><html><body></body></html>');
  const prevWin = globalThis.window;
  const prevDoc = globalThis.document;
  Object.defineProperty(globalThis, 'window', { value: dom.window, configurable: true, writable: true });
  Object.defineProperty(globalThis, 'document', { value: dom.window.document, configurable: true, writable: true });
  let vis = 'visible';
  Object.defineProperty(dom.window.document, 'visibilityState', { get: () => vis, configurable: true });

  try {
    let failNextBatch = false;
    const recHide = makeRecorder({
      onBatch: () => (failNextBatch ? jsonRes({ error: 'boom' }, 503) : jsonRes(null, 204)),
    });
    const engHide = createTelemetryEngine({
      baseUrl: ORIGIN,
      source: 'web_sdk',
      fetcher: recHide.fetcher,
      now: () => 1_700_000_000_000,
      getLang: () => 'ko',
      intervalMs: 120_000,
      attachLifecycle: true,
    });

    // Render is allowed in browser, capped at 1 per (stickerId, variantId).
    assert.equal(engHide.record('render', { stickerId: 'aengkol-01-01' }), true);
    assert.equal(engHide.record('render', { stickerId: 'aengkol-01-01' }), false);
    await tick(20);
    assert.equal(recHide.tickets().length, 1);

    // Hide page -> fires keepalive batch using the prefetched ticket.
    vis = 'hidden';
    dom.window.document.dispatchEvent(new dom.window.Event('visibilitychange'));
    await tick(20);
    assert.equal(recHide.batches().length, 1);
    assert.equal(recHide.batches()[0].init.keepalive, true);
    assert.equal(recHide.batches()[0].init.credentials, 'omit');
    assert.equal(recHide.batches()[0].init.referrerPolicy, 'no-referrer');
    assert.deepEqual(recHide.batches()[0].body.rows, [['aengkol-01-01', 0, 'aengkol-01', 'ko', 'render', 1]]);

    // pagehide with 503 error must NOT retry when keepalive:true.
    vis = 'visible';
    engHide.record('copy', { stickerId: 'aengkol-01-02' });
    await tick(20);
    failNextBatch = true;
    dom.window.dispatchEvent(new dom.window.Event('pagehide'));
    await tick(30);
    assert.equal(recHide.batches().length, 2);
    assert.equal(recHide.batches()[1].init.keepalive, true);

    engHide.close();
  } finally {
    if (prevWin === undefined) delete globalThis.window;
    else Object.defineProperty(globalThis, 'window', { value: prevWin, configurable: true, writable: true });
    if (prevDoc === undefined) delete globalThis.document;
    else Object.defineProperty(globalThis, 'document', { value: prevDoc, configurable: true, writable: true });
  }
});

test('telemetry: retry once on network/5xx with same ticket, re-issue once on 410, drop on 4xx, and refresh near-expiry ticket', async () => {
  // 1) Network failure -> retries once with identical ticket and body.
  let netAttempts = 0;
  const recNet = makeRecorder({
    onBatch: () => {
      netAttempts += 1;
      if (netAttempts === 1) throw new TypeError('offline');
      return jsonRes(null, 204);
    },
  });
  const e1 = createTelemetryEngine({ baseUrl: ORIGIN, source: 'web_sdk', fetcher: recNet.fetcher, now: () => 1_700_000_000_000, getLang: () => 'en', attachLifecycle: false });
  e1.record('pick', { stickerId: 'aengkol-01-01' });
  assert.equal(await e1.flush(), true);
  assert.equal(recNet.batches().length, 2);
  assert.equal(recNet.batches()[0].body.ticket, recNet.batches()[1].body.ticket);
  assert.deepEqual(recNet.batches()[0].body.rows, recNet.batches()[1].body.rows);
  e1.close();

  // 2) Persistent 503 -> attempts exactly twice (1 initial + 1 retry), never throws.
  const rec5xx = makeRecorder({ onBatch: () => jsonRes({ error: 'down' }, 503) });
  const e2 = createTelemetryEngine({ baseUrl: ORIGIN, source: 'web_sdk', fetcher: rec5xx.fetcher, now: () => 1_700_000_000_000, getLang: () => 'en', attachLifecycle: false });
  e2.record('save', { stickerId: 'aengkol-01-02' });
  assert.equal(await e2.flush(), false);
  assert.equal(rec5xx.batches().length, 2);
  assert.equal(rec5xx.batches()[0].body.ticket, rec5xx.batches()[1].body.ticket);
  e2.close();

  // 3) 410 Gone -> requests a fresh ticket and retries once.
  let goneOnce = true;
  const rec410 = makeRecorder({
    onBatch: () => {
      if (goneOnce) { goneOnce = false; return jsonRes({ error: 'TICKET_EXPIRED' }, 410); }
      return jsonRes(null, 204);
    },
  });
  const e3 = createTelemetryEngine({ baseUrl: ORIGIN, source: 'web_sdk', fetcher: rec410.fetcher, now: () => 1_700_000_000_000, getLang: () => 'en', attachLifecycle: false });
  e3.record('copy', { stickerId: 'aengkol-01-03' });
  assert.equal(await e3.flush(), true);
  assert.equal(rec410.batches().length, 2);
  assert.notEqual(rec410.batches()[0].body.ticket, rec410.batches()[1].body.ticket);
  e3.close();

  // 4) 400 / 403 -> dropped immediately with zero retries.
  const rec403 = makeRecorder({ onBatch: () => jsonRes({ error: 'FORBIDDEN' }, 403) });
  const e4 = createTelemetryEngine({ baseUrl: ORIGIN, source: 'web_sdk', fetcher: rec403.fetcher, now: () => 1_700_000_000_000, getLang: () => 'en', attachLifecycle: false });
  e4.record('copy', { stickerId: 'aengkol-01-04' });
  assert.equal(await e4.flush(), false);
  assert.equal(rec403.batches().length, 1);
  e4.close();

  // 5) Ticket within 15s of expiry is refreshed before sending.
  let nowMs = 1_700_000_000_000;
  const recExp = makeRecorder({
    ticketExp: (seq) => (seq === 1 ? Math.floor(nowMs / 1000) + 10 : Math.floor(nowMs / 1000) + 600),
  });
  const e5 = createTelemetryEngine({ baseUrl: ORIGIN, source: 'web_sdk', fetcher: recExp.fetcher, now: () => nowMs, getLang: () => 'en', attachLifecycle: false });
  e5.record('pick', { stickerId: 'aengkol-01-05' });
  await tick(20);
  assert.equal(await e5.flush(), true);
  assert.equal(recExp.tickets().length, 2);
  assert.equal(recExp.batches()[0].body.ticket, 'tk-2');
  e5.close();

  // 6) Request timeout aborts cleanly without throwing.
  let aborted = 0;
  const e6 = createTelemetryEngine({
    baseUrl: ORIGIN,
    source: 'web_sdk',
    timeoutMs: 25,
    fetcher: (_url, init) => new Promise((_res, rej) => {
      init.signal?.addEventListener('abort', () => {
        aborted += 1;
        rej(new Error('aborted'));
      });
    }),
    now: () => 1_700_000_000_000,
    getLang: () => 'en',
    attachLifecycle: false,
  });
  e6.record('copy', { stickerId: 'aengkol-01-06' });
  assert.equal(await e6.flush(), false);
  assert.ok(aborted >= 1);
  e6.close();
});

test('React components wire pick, variant_pick, render, copy and save when telemetry is enabled', async () => {
  const dom = new JSDOM('<!doctype html><html><head></head><body></body></html>', { pretendToBeVisual: true });
  const saved = {};
  const keys = ['window', 'document', 'navigator', 'HTMLElement', 'Node', 'Event', 'InputEvent', 'MouseEvent', 'PointerEvent', 'getComputedStyle', 'IntersectionObserver'];
  for (const k of keys) saved[k] = Object.getOwnPropertyDescriptor(globalThis, k);
  for (const k of keys) {
    if (dom.window[k]) Object.defineProperty(globalThis, k, { value: dom.window[k], configurable: true, writable: true });
  }
  const ioInstances = [];
  globalThis.IntersectionObserver = class FakeIO {
    constructor(cb, opts) {
      this.cb = cb;
      this.opts = opts;
      this.disconnected = false;
      ioInstances.push(this);
    }
    observe() {}
    unobserve() {}
    disconnect() { this.disconnected = true; }
  };
  globalThis.IS_REACT_ACT_ENVIRONMENT = true;

  const React = await import('react');
  const { act } = React;
  const { createRoot } = await import('react-dom/client');
  const { KwayriProvider, KwayriSticker, KwayriPicker, KwayriVariantPicker } = await import('@kwayri/stickers/react');
  const h = React.createElement;

  const fixture = fixtureFetch();
  const rec = makeRecorder();
  const combinedFetch = (url, init) => (String(url).includes('/v1/popularity/') ? rec.fetcher(url, init) : fixture(url, init));
  const client = createKwayri({
    lang: 'en',
    origin: ORIGIN,
    watch: false,
    cache: { storage: memoryStorage() },
    fetch: combinedFetch,
    now: () => 1_700_000_000_000,
    telemetry: { enabled: true, project: 'react-demo' },
  });

  const settle = async (fn, tries = 60) => {
    for (let i = 0; i < tries; i += 1) {
      await act(async () => { await tick(10); });
      if (fn()) return;
    }
    assert.fail('condition not reached');
  };

  try {
    const host = document.createElement('div');
    document.body.append(host);
    const root = createRoot(host);

    // 1) KwayriPicker -> pick + KwayriVariantPicker -> variant_pick
    let picked = null;
    await act(async () => {
      root.render(h(KwayriProvider, { client },
        h(KwayriPicker, { onSelect: (a) => { picked = a; } }),
        h(KwayriVariantPicker, { id: 'bongkkori-01-02', onSelect: () => {} }),
        h(KwayriSticker, { id: 'aengkol-01-01', size: 64 }),
      ));
    });
    await settle(() => host.querySelectorAll('.kw-tile').length > 0 && host.querySelectorAll('.kw-variant').length === 4 && host.querySelector('img[alt="Woohoo!"]'));

    await act(async () => { host.querySelector('.kw-tile').click(); });
    await settle(() => picked);
    await act(async () => { host.querySelectorAll('.kw-variant')[1].click(); });

    // Trigger image load + 50% intersection for 1 second -> render signal
    const img = host.querySelector('img[alt="Woohoo!"]');
    const beforeIo = ioInstances.length;
    await act(async () => { img.dispatchEvent(new dom.window.Event('load')); });
    await settle(() => ioInstances.length > beforeIo);
    const renderIo = ioInstances[ioInstances.length - 1];
    assert.deepEqual(renderIo.opts?.threshold, [0, 0.5]);

    // Below 50% does not trigger render.
    renderIo.cb([{ isIntersecting: true, intersectionRatio: 0.3 }]);
    await act(async () => { await tick(1050); });

    // Above 50% for >1000ms records render.
    renderIo.cb([{ isIntersecting: true, intersectionRatio: 0.75 }]);
    await act(async () => { await tick(1100); });
    assert.equal(renderIo.disconnected, true);

    // Explicit host copy and save signals.
    assert.equal(client.signal('copy', { stickerId: 'aengkol-01-01' }), true);
    assert.equal(client.signal('save', { stickerId: 'bongkkori-01-02', variantId: 'v_alice_wave' }), true);

    assert.equal(await client.telemetry.flush(), true);
    await act(async () => { root.unmount(); });

    assert.equal(rec.batches().length, 1);
    const rows = rec.batches()[0].body.rows;
    assert.ok(rows.some((r) => r[4] === 'pick' && r[0] === picked.id && r[2] === picked.collection.id));
    assert.ok(rows.some((r) => r[4] === 'variant_pick' && r[0] === 'bongkkori-01-02' && r[1] === 'v_alice_wave'));
    assert.ok(rows.some((r) => r[4] === 'render' && r[0] === 'aengkol-01-01' && r[5] === 1));
    assert.ok(rows.some((r) => r[4] === 'copy' && r[0] === 'aengkol-01-01'));
    assert.ok(rows.some((r) => r[4] === 'save' && r[0] === 'bongkkori-01-02' && r[1] === 'v_alice_wave'));
  } finally {
    client.close();
    for (const k of keys) {
      if (saved[k]) Object.defineProperty(globalThis, k, saved[k]);
      else delete globalThis[k];
    }
  }
});

test('telemetry: offline backoff, 429 Retry-After, 403 stop (warn once), and pending cap (R48)', async () => {
  // 1) Offline: 100 record() calls produce at most 1 ticket POST during backoff and cap pending at maxRows * 10.
  let nowMs = 1_700_000_000_000;
  const offlineRec = makeRecorder({
    onTicket: () => { throw new TypeError('offline'); },
  });
  const eng = createTelemetryEngine({
    baseUrl: ORIGIN,
    source: 'web_sdk',
    fetcher: offlineRec.fetcher,
    now: () => nowMs,
    getLang: () => 'en',
    maxRows: 5, // maxPending = 50
    intervalMs: 120_000,
    attachLifecycle: false,
  });
  for (let i = 1; i <= 100; i += 1) {
    eng.record('copy', { stickerId: `pack-${String(i).padStart(3, '0')}`, packId: 'pack' });
  }
  await tick(20);
  assert.equal(offlineRec.tickets().length, 1);
  assert.equal(offlineRec.batches().length, 0);
  assert.equal(eng.pendingSize(), 50);

  // Still inside 30s backoff: more records do NOT trigger another ticket POST.
  nowMs += 29_000;
  eng.record('copy', { stickerId: 'pack-101', packId: 'pack' });
  await tick(20);
  assert.equal(offlineRec.tickets().length, 1);
  assert.equal(eng.pendingSize(), 50);

  // After 30s: 2nd attempt fails -> backoff doubles to 60s.
  nowMs += 2_000;
  eng.record('copy', { stickerId: 'pack-102', packId: 'pack' });
  await tick(20);
  assert.equal(offlineRec.tickets().length, 2);
  nowMs += 59_000;
  eng.record('copy', { stickerId: 'pack-103', packId: 'pack' });
  await tick(20);
  assert.equal(offlineRec.tickets().length, 2);
  nowMs += 2_000;
  eng.record('copy', { stickerId: 'pack-104', packId: 'pack' });
  await tick(20);
  assert.equal(offlineRec.tickets().length, 3);
  eng.close();

  // 2) 429 Retry-After respected.
  let now429 = 1_700_000_000_000;
  const rec429 = makeRecorder({
    onTicket: () => ({ ok: false, status: 429, headers: new Headers({ 'retry-after': '90' }), async json() { return { error: 'RATE_LIMITED' }; } }),
  });
  const e429 = createTelemetryEngine({
    baseUrl: ORIGIN,
    source: 'web_sdk',
    fetcher: rec429.fetcher,
    now: () => now429,
    getLang: () => 'en',
    attachLifecycle: false,
  });
  e429.record('copy', { stickerId: 'aengkol-01-01' });
  await tick(20);
  assert.equal(rec429.tickets().length, 1);
  now429 += 89_000;
  e429.record('copy', { stickerId: 'aengkol-01-02' });
  await tick(20);
  assert.equal(rec429.tickets().length, 1);
  now429 += 2_000;
  e429.record('copy', { stickerId: 'aengkol-01-03' });
  await tick(20);
  assert.equal(rec429.tickets().length, 2);
  e429.close();

  // 3) 403 ORIGIN_OR_APP_REQUIRED stops collection permanently with a single warning.
  let now403 = 1_700_000_000_000;
  const warns = [];
  const origWarn = console.warn;
  console.warn = (...args) => warns.push(args.join(' '));
  try {
    const rec403 = makeRecorder({
      onTicket: () => jsonRes({ error: 'ORIGIN_OR_APP_REQUIRED' }, 403),
    });
    const e403 = createTelemetryEngine({
      baseUrl: ORIGIN,
      source: 'native_sdk',
      fetcher: rec403.fetcher,
      now: () => now403,
      getLang: () => 'ko',
      attachLifecycle: false,
    });
    e403.record('pick', { stickerId: 'aengkol-01-01' });
    await tick(20);
    for (let i = 2; i <= 100; i += 1) {
      e403.record('copy', { stickerId: `pack-${String(i).padStart(3, '0')}`, packId: 'pack' });
    }
    now403 += 7_200_000;
    assert.equal(e403.record('save', { stickerId: 'aengkol-01-05' }), false);
    assert.equal(rec403.tickets().length, 1);
    assert.equal(e403.pendingSize(), 0);
    assert.equal(warns.length, 1);
    e403.close();
  } finally {
    console.warn = origWarn;
  }
});

test('telemetry lang follows client language changes dynamically (R52b)', async () => {
  const { nodeEnv } = await import('../src/env-node.js');
  const { createClient } = await import('../src/client.js');
  let tags = ['ko-KR'];
  let wake;
  const env = { ...nodeEnv, languages: () => tags, onForeground: (fn) => { wake = fn; return () => {}; } };
  const fixture = fixtureFetch();
  const rec = makeRecorder();
  const kw = createClient(env, {
    origin: ORIGIN,
    cache: { storage: memoryStorage() },
    fetch: (url, init) => (String(url).includes('/v1/popularity/') ? rec.fetcher(url, init) : fixture(url, init)),
    now: () => 1_700_000_000_000,
    telemetry: true,
  });
  await kw.stickers.search('사랑');
  assert.equal(kw.lang, 'ko');
  tags = ['en-US'];
  wake();
  await tick(20);
  assert.equal(kw.lang, 'en');
  kw.signal('copy', { stickerId: 'aengkol-01-01' });
  await kw.telemetry.flush();
  assert.equal(rec.batches().length, 1);
  assert.equal(rec.batches()[0].body.rows[0][3], 'en');
  kw.close();
});
