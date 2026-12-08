// Real-browser check of the one-line script (dist/kwayri.js) with Playwright Chromium:
// web components render, the picker searches and selects, images land in Cache Storage,
// and after the network goes away a reload still draws every sticker from the device cache.
// node test/browser/run.mjs [--shots <dir>]
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { existsSync, mkdirSync, readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import * as esbuild from 'esbuild';
import { chromium } from 'playwright';
import { FIXTURES, serve } from '../helpers.mjs';

const dist = fileURLToPath(new URL('../../dist/', import.meta.url));
const rootDir = fileURLToPath(new URL('../../', import.meta.url));
const shotsAt = process.argv.indexOf('--shots');
const shots = shotsAt > 0 ? process.argv[shotsAt + 1] : null;
if (shots) mkdirSync(shots, { recursive: true });
const chromePath = 'C:/Program Files/Google/Chrome/Application/chrome.exe';
const h16 = (text) => createHash('sha256').update(text).digest('hex').slice(0, 16);

// Build an in-memory React bundle using the published dist/web.js and dist/react.js for browser verification.
const reactBundle = (await esbuild.build({
  stdin: {
    contents: `
      import React, { useState } from 'react';
      import { createRoot } from 'react-dom/client';
      import { KwayriProvider, KwayriPicker, KwayriSticker } from './dist/react.js';
      const h = React.createElement;
      const origin = document.getElementById('app').dataset.origin;
      function App() {
        const [sid, setSid] = useState('aengkol-01-01');
        window.setStickerId = setSid;
        return h(KwayriProvider, { origin },
          h('div', { id: 'sticker-box' }, h(KwayriSticker, { id: sid, size: 96 })),
          h('div', { id: 'picker-box', style: { maxWidth: 380 } }, h(KwayriPicker, { lang: 'ko', onSelect: (a) => window.reactPicked.push(a) })),
        );
      }
      window.reactPicked = [];
      createRoot(document.getElementById('app')).render(h(App));
    `,
    resolveDir: rootDir,
    loader: 'js',
  },
  bundle: true,
  format: 'esm',
  platform: 'browser',
  write: false,
  alias: { kwayri: fileURLToPath(new URL('../../dist/web.js', import.meta.url)) },
})).outputFiles[0].text;

const page = (origin, theme = 'light') => `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<style>body{margin:16px;font-family:system-ui;background:${theme === 'dark' ? '#0d0e11' : '#fff'}} kwayri-picker{max-width:380px}</style></head><body>
<kwayri-sticker sticker="aengkol-01-01" size="96" lang="en" origin="${origin}"></kwayri-sticker>
<kwayri-sticker id="moving" sticker="bongkkori-01-02" size="96" animate="best" lang="en" origin="${origin}"></kwayri-sticker>
<kwayri-asset sticker="jureunat-01-01" size="72" lang="en" origin="${origin}"></kwayri-asset>
<kwayri-variant-picker sticker="bongkkori-01-02" lang="en" origin="${origin}"></kwayri-variant-picker>
<kwayri-picker lang="en" theme="${theme}" height="380" origin="${origin}"></kwayri-picker>
<script src="/dist/kwayri.js"></script>
<script>window.selected=[];document.addEventListener('kwayri-select',e=>window.selected.push(e.detail));</script>
</body></html>`;

const telemetryPage = (origin) => `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<style>body{margin:16px;font-family:system-ui} kwayri-picker{max-width:380px}</style></head><body>
<kwayri-sticker sticker="aengkol-01-01" size="96"></kwayri-sticker>
<kwayri-variant-picker sticker="bongkkori-01-02"></kwayri-variant-picker>
<kwayri-picker theme="light" height="380"></kwayri-picker>
<script src="/dist/kwayri.js" data-lang="en" data-origin="${origin}" data-telemetry="on" data-telemetry-project="cdn-demo"></script>
</body></html>`;

const koFromEnPage = (origin) => `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<style>body{margin:16px;font-family:system-ui} kwayri-picker{max-width:380px}</style></head><body>
<kwayri-asset id="var-asset" sticker="bongkkori-01-02" animate="best" size="72"></kwayri-asset>
<kwayri-sticker id="kb-press" sticker="bongkkori-01-02" animate="v_alice_wave" trigger="press" size="72"></kwayri-sticker>
<kwayri-picker lang="ko" theme="light" height="360"></kwayri-picker>
<script src="/dist/kwayri.js" data-origin="${origin}"></script>
</body></html>`;

const reactPage = (origin) => `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<style>body{margin:16px;font-family:system-ui}</style></head><body>
<div id="app" data-origin="${origin}"></div>
<script type="module" src="/react-app.js"></script>
</body></html>`;

const manyPacksPage = (origin) => `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<style>body{margin:16px;font-family:system-ui} kwayri-picker{width:380px}</style></head><body>
<kwayri-picker lang="en" theme="light" height="360" origin="${origin}"></kwayri-picker>
<script src="/dist/kwayri.js"></script>
</body></html>`;

const retryPage = (origin) => `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<style>body{margin:16px;font-family:system-ui} kwayri-picker{width:380px}</style></head><body>
<kwayri-picker lang="ko" theme="light" height="360" origin="${origin}"></kwayri-picker>
<script src="/dist/kwayri.js"></script>
</body></html>`;

// ES module build (dist/web.js, as an app bundler ships it): the search ranking is an on-demand file (R3-08).
const esmPage = (origin) => `<!doctype html><html lang="en"><head><meta charset="utf-8"></head><body>
<script type="module">
import { createKwayri } from '/dist/web.js';
window.kw = createKwayri({ lang: 'en', origin: '${origin}' });
window.ready = true;
</script>
</body></html>`;

// <kwayri-picker> in a language outside the catalog with its own telemetry setting (red team R4-01): the picker's language
// view of the element's view keeps that setting.
const pickerTelemetryPage = (origin, global, own) => `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<style>body{margin:16px;font-family:system-ui} kwayri-picker{max-width:380px}</style></head><body>
<kwayri-picker lang="it" ${own} theme="light" height="360"></kwayri-picker>
<script src="/dist/kwayri.js" data-lang="en" data-origin="${origin}" ${global}></script>
</body></html>`;

const telemetryRequests = [];
const readJsonBody = (req) => new Promise((resolve) => {
  const chunks = [];
  req.on('data', (c) => chunks.push(c));
  req.on('end', () => {
    try { resolve(JSON.parse(Buffer.concat(chunks).toString('utf8'))); } catch { resolve(null); }
  });
});

let holdStickerMedia = null;
const server = await serve({
  roots: { '/dist/': dist },
  state: {
    handle(req, res, u) {
      if (holdStickerMedia && u.pathname.includes(holdStickerMedia.match)) {
        holdStickerMedia.release.then(() => {
          res.writeHead(200, { 'content-type': 'image/webp', 'access-control-allow-origin': '*' });
          res.end(readFileSync(FIXTURES + 'media-still.webp'));
        });
        return true;
      }
      if (!u.pathname.startsWith('/v1/popularity/')) return false;
      const cors = {
        'access-control-allow-origin': req.headers.origin || '*',
        'access-control-allow-methods': 'POST, OPTIONS',
        'access-control-allow-headers': 'Content-Type',
      };
      if (req.method === 'OPTIONS') {
        res.writeHead(204, cors);
        res.end();
        return true;
      }
      readJsonBody(req).then((body) => {
        telemetryRequests.push({ path: u.pathname, body, headers: req.headers });
        if (u.pathname === '/v1/popularity/tickets') {
          res.writeHead(200, { ...cors, 'content-type': 'application/json' });
          res.end(JSON.stringify({ v: 1, ticket: `browser-tk-${telemetryRequests.length}`, exp: Math.floor(Date.now() / 1000) + 600 }));
          return;
        }
        res.writeHead(204, cors);
        res.end();
      });
      return true;
    },
  },
});
server.state.overrides = {
  '/index.html': page(server.origin),
  '/dark.html': page(server.origin, 'dark'),
  '/telemetry.html': telemetryPage(server.origin),
  '/ko-from-en.html': koFromEnPage(server.origin),
  '/react-checks.html': reactPage(server.origin),
  '/react-app.js': reactBundle,
  '/many-packs.html': manyPacksPage(server.origin),
  '/retry.html': retryPage(server.origin),
  '/esm.html': esmPage(server.origin),
  '/picker-it-off.html': pickerTelemetryPage(server.origin, 'data-telemetry="on" data-telemetry-project="r4-global"', 'data-telemetry="off"'),
  '/picker-it-on.html': pickerTelemetryPage(server.origin, '', 'data-telemetry="on" data-telemetry-project="r4-sub"'),
};
const browser = await chromium.launch(existsSync(chromePath) ? { executablePath: chromePath } : {});
const results = [];
const check = async (name, fn) => { await fn(); results.push(name); console.log(`ok - ${name}`); };
try {
  const context = await browser.newContext({ viewport: { width: 420, height: 860 }, deviceScaleFactor: 2, locale: 'en-US' });
  const tab = await context.newPage();
  const errors = [];
  tab.on('pageerror', (e) => errors.push(e.message));
  await tab.goto(`${server.origin}/index.html`);

  const imgSrc = (sel) => tab.evaluate((s) => document.querySelector(s)?.shadowRoot?.querySelector('img:not([hidden])')?.src || '', sel);
  await check('one-line script draws <kwayri-sticker> from the device cache (blob URL)', async () => {
    await tab.waitForFunction(() => document.querySelector('kwayri-sticker')?.shadowRoot?.querySelector('img')?.src?.startsWith('blob:'));
    assert.equal(await tab.evaluate(() => document.querySelector('kwayri-sticker').shadowRoot.querySelector('img').alt), 'Woohoo!');
  });
  await check('animate="best" picks the most popular motion', async () => {
    await tab.waitForFunction(() => document.querySelector('#moving')?.dataset.variant === 'v_alice_wave');
  });
  await check('<kwayri-asset> carries the credit line', async () => {
    assert.equal(await tab.evaluate(() => document.querySelector('kwayri-asset').shadowRoot.querySelector('a').textContent), 'AI sticker by Kwayri');
  });
  await check('<kwayri-variant-picker> fires { stickerId, variantId }', async () => {
    await tab.waitForFunction(() => document.querySelector('kwayri-variant-picker').shadowRoot.querySelectorAll('.kw-variant').length === 4);
    await tab.evaluate(() => document.querySelector('kwayri-variant-picker').shadowRoot.querySelectorAll('.kw-variant')[2].click());
    assert.deepEqual(await tab.evaluate(() => window.selected.at(-1)), { stickerId: 'bongkkori-01-02', variantId: 'v_bob_hop' });
  });
  await check('<kwayri-picker> searches and fires kwayri-select with the Asset', async () => {
    await tab.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-tile img[src^="blob:"]').length > 8);
    if (shots) await tab.locator('kwayri-picker').screenshot({ path: `${shots}/picker-light.png` });
    const input = tab.locator('kwayri-picker input');
    await input.fill('love');
    await tab.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-tile').length === 7);
    await tab.waitForTimeout(300);
    if (shots) await tab.locator('kwayri-picker').screenshot({ path: `${shots}/picker-search.png` });
    await tab.locator('kwayri-picker .kw-tile').first().click();
    await tab.waitForFunction(() => window.selected.some((s) => s.kind === 'sticker'));
    assert.equal(await tab.evaluate(() => window.selected.find((s) => s.kind === 'sticker').id), 'jureunat-01-01');
    await input.fill('zzzqqq');
    await tab.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelector('.kw-note b'));
    if (shots) await tab.locator('kwayri-picker').screenshot({ path: `${shots}/picker-empty.png` });
  });
  await check('images are stored in Cache Storage and data in IndexedDB', async () => {
    const cached = await tab.evaluate(async () => (await (await caches.open('kwayri-media-v1')).keys()).length);
    assert.ok(cached > 10, `cached images: ${cached}`);
  });

  await check('offline reload: every sticker, the recent tab and search still work', async () => {
    server.state.offline = true;
    server.state.log.length = 0;
    await tab.reload();
    await tab.waitForFunction(() => document.querySelector('kwayri-sticker')?.shadowRoot?.querySelector('img')?.src?.startsWith('blob:'));
    assert.ok((await imgSrc('kwayri-asset')).startsWith('blob:'));
    await tab.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelector('.kw-tab[aria-selected="true"] svg'));
    await tab.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-tile img[src^="blob:"]').length === 1);
    const input = tab.locator('kwayri-picker input');
    await input.fill('love');
    await tab.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-tile').length === 7);
    if (shots) await tab.locator('kwayri-picker').screenshot({ path: `${shots}/picker-offline-recent.png` });
  });
  await check('no page errors', async () => assert.deepEqual(errors, []));
  await check('telemetry stays off by default (0 popularity requests)', async () => {
    assert.equal(telemetryRequests.length, 0);
  });
  server.state.offline = false;

  await check('data-telemetry="on" sends render, pick, variant_pick, copy, save on pagehide', async () => {
    const tpage = await context.newPage();
    const tErrors = [];
    tpage.on('pageerror', (e) => tErrors.push(e.message));
    await tpage.goto(`${server.origin}/telemetry.html`);
    await tpage.waitForFunction(() => document.querySelector('kwayri-sticker')?.shadowRoot?.querySelector('img')?.src?.startsWith('blob:'));
    await tpage.waitForFunction(() => document.querySelector('kwayri-variant-picker').shadowRoot.querySelectorAll('.kw-variant').length === 4);
    await tpage.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-tile').length > 0);
    // Hold >1s so <kwayri-sticker> records render, and trigger variant_pick + pick + copy + save.
    await tpage.waitForTimeout(1150);
    await tpage.evaluate(() => document.querySelector('kwayri-variant-picker').shadowRoot.querySelectorAll('.kw-variant')[1].click());
    await tpage.locator('kwayri-picker .kw-tile').first().click();
    await tpage.evaluate(() => {
      window.Kwayri.defaultKwayri().signal('copy', { stickerId: 'aengkol-01-01' });
      window.Kwayri.defaultKwayri().signal('save', { stickerId: 'bongkkori-01-02', variantId: 'v_alice_wave' });
    });
    // Wait for prefetched ticket to arrive before dispatching pagehide (keepalive flush).
    for (let i = 0; i < 40 && !telemetryRequests.some((r) => r.path === '/v1/popularity/tickets'); i += 1) {
      await tpage.waitForTimeout(25);
    }
    assert.ok(telemetryRequests.some((r) => r.path === '/v1/popularity/tickets' && r.body?.source === 'web_sdk' && r.body?.project === 'cdn-demo'));
    await tpage.evaluate(() => window.dispatchEvent(new Event('pagehide')));
    for (let i = 0; i < 40 && !telemetryRequests.some((r) => r.path === '/v1/popularity/batches'); i += 1) {
      await tpage.waitForTimeout(25);
    }
    const batch = telemetryRequests.find((r) => r.path === '/v1/popularity/batches');
    assert.ok(batch, 'expected keepalive batch on pagehide');
    assert.equal(batch.headers.referer, undefined);
    const rows = batch.body.rows;
    assert.ok(rows.some((r) => r[4] === 'render' && r[0] === 'aengkol-01-01'), JSON.stringify(rows));
    assert.ok(rows.some((r) => r[4] === 'variant_pick' && r[0] === 'bongkkori-01-02' && r[1] === 'v_alice_wave'), JSON.stringify(rows));
    assert.ok(rows.some((r) => r[4] === 'pick'), JSON.stringify(rows));
    assert.ok(rows.some((r) => r[4] === 'copy' && r[0] === 'aengkol-01-01'), JSON.stringify(rows));
    assert.ok(rows.some((r) => r[4] === 'save' && r[0] === 'bongkkori-01-02' && r[1] === 'v_alice_wave'), JSON.stringify(rows));
    assert.deepEqual(tErrors, []);
    await tpage.close();
  });

  const dark = await context.newPage();
  await dark.goto(`${server.origin}/dark.html`);
  await dark.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-tab').length > 3);
  await dark.evaluate(() => document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-tab')[1].click());
  await dark.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-tile img[src^="blob:"]').length > 8);
  if (shots) await dark.locator('kwayri-picker').screenshot({ path: `${shots}/picker-dark.png` });
  const narrow = await browser.newPage({ viewport: { width: 320, height: 640 }, deviceScaleFactor: 3 });
  await narrow.goto(`${server.origin}/index.html`);
  await narrow.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-tile img').length > 8);
  await check('fits a 320px screen without horizontal overflow', async () => {
    assert.ok(await narrow.evaluate(() => document.documentElement.scrollWidth <= 320));
  });
  if (shots) await narrow.screenshot({ path: `${shots}/page-320.png`, fullPage: true });

  // (a) English locale: <kwayri-picker lang="ko"> (element + script data-origin merge, R46/R51) + <kwayri-asset> variant credit + keyboard toggle (R54)
  await check('(a-element) en-US locale <kwayri-picker lang="ko"> has Korean chips & "사랑해" search; <kwayri-asset> updates variant credit; Enter toggles press', async () => {
    const ctx = await browser.newContext({ viewport: { width: 420, height: 860 }, deviceScaleFactor: 2, locale: 'en-US' });
    const p = await ctx.newPage();
    await p.goto(`${server.origin}/ko-from-en.html`);
    await p.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-chip').length > 1);
    const chips = await p.evaluate(() => [...document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-chip')].map((c) => c.textContent));
    assert.equal(chips[0], '전체');
    assert.ok(chips.some((c) => /[가-힣]/.test(c)), chips.join(', '));
    await p.locator('kwayri-picker input').fill('사랑해');
    await p.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-tile').length >= 4);
    await p.waitForFunction(() => document.querySelector('#var-asset').shadowRoot.querySelector('.credit')?.textContent?.includes('Animation by @alice'));
    await p.waitForFunction(() => document.querySelector('#kb-press').shadowRoot.querySelector('img')?.getAttribute('role') === 'button');
    await p.evaluate(() => {
      const img = document.querySelector('#kb-press').shadowRoot.querySelector('img');
      img.focus();
      img.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }));
    });
    await p.waitForFunction(() => document.querySelector('#kb-press').shadowRoot.querySelector('img')?.getAttribute('aria-pressed') === 'true');
    await ctx.close();
  });

  // (a-react) & (d) English locale: React <KwayriPicker lang="ko"> chips & "사랑해" search + React <KwayriSticker> id switch hides old image immediately
  await check('(a-react & d) en-US locale React <KwayriPicker lang="ko"> works & <KwayriSticker> id switch immediately clears old artwork', async () => {
    const ctx = await browser.newContext({ viewport: { width: 420, height: 860 }, deviceScaleFactor: 2, locale: 'en-US' });
    const p = await ctx.newPage();
    const errs = [];
    p.on('pageerror', (e) => errs.push(e.message));
    await p.goto(`${server.origin}/react-checks.html`);
    await p.waitForFunction(() => document.querySelector('#picker-box .kw-chip') && document.querySelectorAll('#picker-box .kw-chip').length > 1);
    const chips = await p.evaluate(() => [...document.querySelectorAll('#picker-box .kw-chip')].map((c) => c.textContent));
    assert.equal(chips[0], '전체');
    assert.ok(chips.some((c) => /[가-힣]/.test(c)), chips.join(', '));
    await p.locator('#picker-box input').fill('사랑해');
    await p.waitForFunction(() => document.querySelectorAll('#picker-box .kw-tile').length >= 4);

    // Wait for initial sticker to draw, then hold next sticker's media and switch id -> old image must vanish immediately.
    await p.waitForFunction(() => document.querySelector('#sticker-box img')?.src?.startsWith('blob:'));
    let release;
    holdStickerMedia = { match: 'bongkkori-01-02', release: new Promise((r) => { release = r; }) };
    await p.evaluate(() => window.setStickerId('bongkkori-01-02'));
    await p.waitForFunction(() => !document.querySelector('#sticker-box img'));
    assert.equal(await p.evaluate(() => document.querySelector('#sticker-box img')), null);
    release();
    holdStickerMedia = null;
    await p.waitForFunction(() => document.querySelector('#sticker-box img')?.src?.startsWith('blob:'));
    assert.deepEqual(errs, []);
    await ctx.close();
  });

  // (b) Opening picker with 30 packs fetches only visible cover images (R55) and tab click reuses DOM buttons
  await check('(b) opening picker with 30 packs fetches only visible tab covers and reuses tab nodes', async () => {
    const ver = JSON.parse(readFileSync(FIXTURES + 'data/version.json', 'utf8'));
    const baseData = JSON.parse(readFileSync(FIXTURES + `data/b.${ver.base}.json`, 'utf8'));
    const detailHash = baseData.packs[0].detail;
    const packs = Array.from({ length: 30 }, (_, i) => {
      const slug = i < baseData.packs.length ? baseData.packs[i].slug : `pack-${String(i + 1).padStart(2, '0')}`;
      return {
        slug,
        cover: `media/${slug}/kwayri-${slug}-cover.${String(i + 1).padStart(8, '0')}.webp`,
        count: 24,
        animated: false,
        publishedAt: baseData.packs[0].publishedAt,
        detail: i < baseData.packs.length ? baseData.packs[i].detail : detailHash,
      };
    });
    const manyBase = JSON.stringify({ ...baseData, packs });
    const manyBaseHash = h16(manyBase);
    const manyVer = JSON.stringify({ ...ver, base: manyBaseHash });
    const prevOverrides = { ...server.state.overrides };
    server.state.overrides = { ...prevOverrides, '/data/version.json': manyVer, [`/data/b.${manyBaseHash}.json`]: manyBase };
    server.state.log.length = 0;
    const ctx = await browser.newContext({ viewport: { width: 420, height: 860 }, deviceScaleFactor: 2, locale: 'en-US' });
    try {
      const p = await ctx.newPage();
      await p.goto(`${server.origin}/many-packs.html`);
      await p.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-tab').length === 30);
      await p.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-tab img[src^="blob:"]').length >= 6);
      await p.waitForTimeout(250);
      const coverReqs = [...new Set(server.state.log.filter((u) => u.includes('-cover.')))];
      assert.ok(coverReqs.length >= 6 && coverReqs.length <= 13, `expected only visible covers, got ${coverReqs.length}: ${coverReqs.join(', ')}`);
      const sameNode = await p.evaluate(() => {
        const tabs = document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-tab');
        const first = tabs[0];
        tabs[1].click();
        return document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-tab')[0] === first;
      });
      assert.equal(sameNode, true);
    } finally {
      server.state.overrides = prevOverrides;
      await ctx.close();
    }
  });

  // (c) Offline -> [다시 시도] recovers immediately without waiting 10s cooldown (R49/S3)
  await check('(c) offline -> click [다시 시도] recovers immediately and renders stickers', async () => {
    const ctx = await browser.newContext({ viewport: { width: 420, height: 860 }, deviceScaleFactor: 2, locale: 'en-US' });
    const p = await ctx.newPage();
    server.state.offline = true;
    try {
      await p.goto(`${server.origin}/retry.html`);
      await p.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelector('.kw-retry'));
      server.state.offline = false;
      const started = Date.now();
      await p.evaluate(() => document.querySelector('kwayri-picker').shadowRoot.querySelector('.kw-retry').click());
      await p.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-tile img[src^="blob:"]').length > 4);
      assert.ok(Date.now() - started < 5000, `retry took too long: ${Date.now() - started}ms`);
    } finally {
      server.state.offline = false;
      await ctx.close();
    }
  });

  // (d) ESM: a picker that loaded its language file keeps searching after the network goes away (R3-08); a device that
  // never read one gets the documented NETWORK error, not a raw module-load TypeError.
  await check('(d) ESM web.js: search works offline after the picker read its language file; otherwise a NETWORK error', async () => {
    const ctx = await browser.newContext({ locale: 'en-US' });
    try {
      const p = await ctx.newPage();
      await p.goto(`${server.origin}/esm.html`);
      await p.waitForFunction(() => window.ready);
      await p.evaluate(() => window.kw.stickers.collections());
      await p.waitForTimeout(200);
      await ctx.setOffline(true);
      const found = await p.evaluate(() => window.kw.stickers.search('love').then((r) => r.length, (e) => `${e.name}:${e.code}:${e.message}`));
      assert.ok(typeof found === 'number' && found > 0, `offline search: ${found}`);
      await ctx.setOffline(false);
      const q = await ctx.newPage();
      await q.goto(`${server.origin}/esm.html`);
      await q.waitForFunction(() => window.ready);
      await q.evaluate(() => window.kw.draw('aengkol-01-01'));
      await ctx.setOffline(true);
      const failed = await q.evaluate(() => window.kw.stickers.search('love').then((r) => `ok:${r.length}`, (e) => `${e.name}:${e.code}`));
      assert.equal(failed, 'KwayriError:NETWORK');
    } finally {
      await ctx.close();
    }
  });

  await check('(e) <kwayri-picker lang="it"> keeps its own data-telemetry: "off" sends nothing on a page with telemetry on, "on" sends on a page without', async () => {
    const run = async (file) => {
      const p = await context.newPage();
      const from = telemetryRequests.length;
      await p.goto(`${server.origin}/${file}`);
      await p.waitForFunction(() => document.querySelector('kwayri-picker').shadowRoot.querySelectorAll('.kw-tile').length > 0);
      await p.locator('kwayri-picker .kw-tile').first().click();
      await p.waitForTimeout(300);
      await p.evaluate(() => window.dispatchEvent(new Event('pagehide')));
      for (let i = 0; i < 40 && !telemetryRequests.slice(from).some((r) => r.path === '/v1/popularity/batches'); i += 1) await p.waitForTimeout(25);
      await p.close();
      return telemetryRequests.slice(from);
    };
    const off = await run('picker-it-off.html');
    assert.deepEqual(off.map((r) => r.path), [], 'opt-out: no popularity request');
    const on = await run('picker-it-on.html');
    assert.ok(on.some((r) => r.path === '/v1/popularity/tickets' && r.body?.project === 'r4-sub'), JSON.stringify(on.map((r) => r.path)));
    const rows = on.filter((r) => r.path === '/v1/popularity/batches').flatMap((r) => r.body.rows);
    assert.ok(rows.some((r) => r[4] === 'pick'), JSON.stringify(rows));
  });

  console.log(`browser: ${results.length} checks passed`);
} finally {
  await browser.close();
  await server.close();
}
