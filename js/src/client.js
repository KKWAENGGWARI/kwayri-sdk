// The client: daily catalog check, one language file, on-device search and caches (docs/CACHE.md, docs/DELIVERY.md).
import { ATTRIBUTION, STATIC_ORIGIN, fileOf, pickFile, toAsset, wantsMotion } from './asset.js';
import { LANGUAGES, languageChain, pickLanguage } from './lang.js';
import { LRU } from './lru.js';
import { hex } from './media-code.js';
import { packOf } from './search.js';
import { createTelemetry } from './telemetry.js';

export { STATIC_ORIGIN };
const HOUR = 3600e3;
// Delivery format and its root address are frozen together (docs/DELIVERY.md §6): format 2 reads data/version.json forever;
// an incompatible format gets a new root path, so a released SDK never meets a format it cannot read at its own address.
const FORMAT = 2;
const ROOT = 'data/version.json';
const CONSOLE_URL = 'https://platform.kwayri.ai/console';
const RECENT_MAX = 24;
let devWarned = false;

export class KwayriError extends Error {
  constructor(code, message, extra) {
    super(message || code);
    Object.assign(this, extra, { name: 'KwayriError', code });
  }
}

const err = (code, msg, extra) => new KwayriError(code, msg, extra);
const trimSlash = (url) => String(url).replace(/\/+$/, '');
const isArr = Array.isArray;
const isObj = (v) => v && typeof v === 'object' && !isArr(v);
const toSet = (a) => new Set(a || []);
const retrySec = (res) => (res.status === 429 && Number(res.headers?.get?.('retry-after'))) || 0;

// Keys are kw2:… for the default origin; other origins (a mirror, a dev server) get their own prefix so caches never mix.
function wrapStorage(adapter, prefix) {
  const safe = async (fn, fallback) => { try { return await fn(); } catch { return fallback; } };
  return {
    get: (k) => safe(async () => JSON.parse((adapter && await adapter.get(prefix + k)) || 'null'), null),
    // Storage full or blocked: memory keeps working.
    set: (k, v) => safe(() => adapter?.set(prefix + k, JSON.stringify(v))),
    delete: (k) => safe(() => adapter?.delete(prefix + k)),
  };
}

export function createClient(env, options = {}) {
  const origin = trimSlash(options.origin || STATIC_ORIGIN);
  const site = trimSlash(options.site || STATIC_ORIGIN);
  const appId = String(options.appId || '').trim();
  const dev = options.dev ?? env.isDev?.() ?? false;
  const rootPath = appId ? `${ROOT}?app=${encodeURIComponent(appId)}` : ROOT;
  const interval = (options.refreshInterval ?? 24 * HOUR) * (1 + Math.random() * 0.1);
  const now = options.now || Date.now;
  const fetcher = options.fetch || ((...args) => globalThis.fetch(...args));
  const cacheOption = options.cache ?? {};
  const store = wrapStorage(cacheOption === false ? null : env.storage(cacheOption), (origin === STATIC_ORIGIN ? '' : `${origin}|`) + 'kw2:');
  const media = cacheOption === false ? null : env.media(cacheOption);
  const subtle = globalThis.crypto?.subtle;

  const memory = LRU(80);
  const pending = new Map();
  let root = null; // { data, etag, at }
  let held = {}; // bundle name -> hash of the copy we keep
  const failed = new Map(); // name+hash -> when a download last failed (no retry storm while a file is broken)
  let nextTry = 0;
  let rateUntil = 0;
  let used = false;
  let authErr = null;
  let withdrawn;
  let withdrawnHash = null;
  let recent = null;
  let first; // the client createClient returns; clientForLang() adds language views to it
  const kids = []; // separate clients for another origin (their own cache)
  // Language views over this one cache (R46): { pref (asked language), lang (in use), ls (listeners), t (own telemetry) }.
  const views = new Set();

  const once = (name, work) => {
    if (!pending.has(name)) pending.set(name, work().finally(() => pending.delete(name)));
    return pending.get(name);
  };
  const emit = (event, only) => (only ? [only] : views).forEach((v) => v.ls.forEach((fn) => { try { fn(event); } catch { /* a listener must not break others */ } }));
  const isWithdrawn = (id) => withdrawn.stickers.has(id) || withdrawn.packs.has(packOf(id));
  const heldOf = (p) => Object.keys(held).filter((k) => k.startsWith(p));
  const langsOf = (r) => (r?.langs ? Object.keys(r.langs) : LANGUAGES);
  const packRow = (b, slug) => b?.packs?.find((p) => p.slug === slug);
  const bumpRate = (sec) => { if (sec) rateUntil = Math.max(rateUntil, now() + sec * 1000); };

  // Data and images may live on another host the root names (`files`, https only) — moved without a new SDK.
  const hostOf = (r) => (/^https:\/\//.test(r?.files || '') ? trimSlash(r.files) : origin);
  const files = () => hostOf(root?.data);

  // One request with a time limit that covers the body too; never leaves a timer behind.
  async function request(path, init = {}, ms = 15000, host = origin) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), options.timeout ?? ms);
    try {
      const res = await fetcher(`${host}/${path}`, { ...init, signal: controller.signal });
      return { status: res.status, headers: res.headers, text: res.status === 200 || res.status === 403 ? await res.text() : '' };
    } catch (error) {
      throw err('NETWORK', path, { cause: error });
    } finally {
      clearTimeout(timer);
    }
  }

  // Which file a bundle is in this root, and how to tell it is right (docs/CACHE.md §3.5).
  function where(name, r, parent) {
    const [kind, arg] = name.split(':');
    const hash = kind === 'lang' ? r.langs?.[arg] : kind === 'pack' ? packRow(parent, arg)?.detail : kind === 'variant' ? parent?.stickers?.[arg]?.manifest : r[kind];
    if (typeof hash !== 'string') return null;
    const enc = arg ? encodeURIComponent(arg) : '';
    const path = `data/${kind === 'withdrawn' ? `withdrawn.json?v=${hash}` : `${kind === 'base' ? `b.${hash}` : kind === 'variants' ? `variants/index.${hash}` : kind === 'variant' ? `variants/${enc}/${hash}` : `${kind[0]}/${enc}.${hash}`}.json`}`;
    // base·l·p carry v: 2; withdrawn and variants are shared with the server writer and keep their own format.
    const ok = (d) => kind === 'withdrawn' || (kind === 'variant' ? isArr(d.variants) : kind === 'base' ? isArr(d.packs) && isArr(d.stickers) : kind === 'pack' ? d.slug === arg && isArr(d.stickers) : isObj(d.stickers) && (kind !== 'lang' || d.lang === arg));
    return { path, hash, ok, plain: kind[0] === 'w' || kind[0] === 'v' };
  }

  // Download, check the bytes against the name's hash and the shape; throws on anything wrong (the caller keeps the last good copy).
  async function fetchFile({ path, hash, plain, ok }, r) {
    const res = await request(path, {}, 15000, hostOf(r));
    if (res.status !== 200) {
      bumpRate(retrySec(res));
      throw err(res.status === 404 ? 'NOT_FOUND' : 'NETWORK', path);
    }
    if (subtle && hash) {
      const digest = hex(new Uint8Array(await subtle.digest('SHA-256', new TextEncoder().encode(res.text))), 0, 8);
      if (digest !== hash) throw err('CORRUPT', path);
    }
    let data;
    try { data = JSON.parse(res.text); } catch { /* checked below */ }
    if (!isObj(data) || (!plain && data.v !== FORMAT) || !ok(data)) throw err('CORRUPT', path);
    return data;
  }

  const saveRoot = () => root && store.set('root', { ...root, held });
  async function keep(name, hash, data) {
    memory.set(name, { h: hash, data });
    await store.set(name, { h: hash, at: now(), data });
    if (held[name] !== hash) { held[name] = hash; await saveRoot(); }
  }
  async function forget(name) {
    memory.delete(name);
    delete held[name];
    await Promise.all([store.delete(name), saveRoot()]);
  }
  async function stored(name) {
    if (memory.has(name)) return memory.get(name);
    const hit = await store.get(name);
    if (hit) memory.set(name, hit);
    return hit;
  }

  // Load one bundle: cached copy with the right hash, else download. With `strict` (check/refresh) it skips fallback/cooldown and stages writes if `strict` is an array.
  async function bundle(name, r = root?.data, parent, strict) {
    const hit = await stored(name);
    const isPack = name.startsWith('pack:');
    const spot = r && where(name, r, parent ?? (isPack ? await bundle('base', r) : null));
    if (spot && hit?.h === spot.hash) return hit.data;
    const key = spot && name + spot.hash;
    if (!spot || (!strict && failed.get(key) + 6e4 > now())) {
      if (!strict && hit) return hit.data;
      throw err(!spot && (strict || isPack) ? 'NOT_FOUND' : 'NETWORK', name);
    }
    try {
      const load = async () => {
        const data = await fetchFile(spot, r);
        if (isArr(strict)) strict.push([name, spot.hash, data]);
        else await keep(name, spot.hash, data);
        return data;
      };
      return await (isArr(strict) ? load() : once(key, load));
    } catch (error) {
      if (!strict) {
        failed.set(key, now());
        if (hit) return hit.data;
      }
      throw error;
    }
  }

  function applyWithdrawn(data, h) {
    withdrawn = { stickers: toSet(data?.stickers), packs: toSet(data?.packs), variants: toSet(data?.variants) };
    if (h !== undefined) withdrawnHash = h;
  }
  applyWithdrawn();
  // Withdrawn: drop pack data we hold for withdrawn packs and the recent entries (pictures are never drawn again and age out of the image cache).
  async function cleanWithdrawn() {
    for (const name of heldOf('pack:')) if (withdrawn.packs.has(name.slice(5))) await forget(name);
    const list = await recentList();
    if (list.some(isWithdrawn)) await saveRecent(list.filter((id) => !isWithdrawn(id)));
  }

  // The language file to use with root `r` for a view that asked for `pref` (none: the device's): the first of the chain the catalog has.
  const langIn = (r, pref) => {
    const list = langsOf(r);
    const picked = pickLanguage(pref ? [pref] : env.languages(), list);
    return languageChain(picked, list).find((code) => r?.langs?.[code]) || picked;
  };

  // The daily check (docs/CACHE.md §3). Children first, root last: a failure leaves the last good set in place. Never throws.
  const canCheck = () => (!root || stale() || authErr) && now() >= nextTry;
  function check() {
    return once('check', async () => {
      // First install retries on the next use after a short pause; a working client waits an hour (or Retry-After).
      const fail = (retryAfter) => {
        bumpRate(retryAfter);
        nextTry = Math.max(nextTry, now() + (retryAfter ? retryAfter * 1000 : root ? HOUR : 10e3));
        return false;
      };
      let res;
      try {
        const init = env.revalidates ? { cache: 'no-cache' } : root?.etag ? { headers: { 'If-None-Match': root.etag } } : {};
        res = await request(rootPath, init, 8000);
      } catch { return fail(); }
      if (res.status === 403) {
        try { authErr = JSON.parse(res.text)?.error; } catch { /* default */ }
        authErr ||= 'APP_ID_INVALID';
        return fail();
      }
      // 304, or a 200 with the same root (browsers answer their own revalidation with 200): nothing changed.
      if (root && (res.status === 304 || res.text === JSON.stringify(root.data))) {
        authErr = null;
        root.at = now();
        await saveRoot();
        await syncWithdrawn(true);
        return true;
      }
      if (res.status !== 200) return fail(retrySec(res));
      let next;
      try { next = JSON.parse(res.text); } catch { return fail(); }
      if (!isObj(next) || next.v !== FORMAT || typeof next.base !== 'string' || !isObj(next.langs)) {
        // Not a format-2 root: this address only ever serves format 2 (a newer format has its own root path), so this is a
        // bad deploy — keep the cache and keep checking; fixing the deploy recovers by itself. No "update the SDK" hint: a new SDK would not help here.
        return fail();
      }
      const old = root?.data || {};
      const stage = [];
      try {
        // Needed before the switch: base and one language file of the chain per language view. Pack details and variants
        // we hold follow in the same pass but may fail alone (they fall back to the last good copy and retry later).
        const base = await bundle('base', next, null, stage);
        // Language files only for views that read one (search, picker) or whose file this device holds: a view that only
        // draws never downloads one, and a closed view is no longer in `views`.
        const uses = heldOf('lang:').length;
        const langs = {}; // preferred language of each reading view -> the file it gets
        for (const v of views) if (v.reads || held['lang:' + v.lang]) langs[langIn(next, v.pref)] = 0;
        for (const pick in langs) {
          const chain = languageChain(pick, langsOf(next)).filter((c) => next.langs[c]);
          // The preferred language that fails while we hold an older copy of it: keep the whole last good set (retry later)
          // rather than switch the app to another language. Only a device without that language moves down the chain.
          let got = null;
          for (const code of chain) {
            got = await bundle('lang:' + code, next, null, stage).then(() => code, () => null);
            if (got) break;
            if (await stored('lang:' + code)) throw err('NETWORK');
          }
          if (uses && chain.length && !got) throw err('NETWORK');
          langs[pick] = got || pick;
        }
        let nextW;
        if (next.withdrawn && next.withdrawn !== withdrawnHash) nextW = await bundle('withdrawn', next, null, stage);
        const gone = [];
        await Promise.all(heldOf('pack:').map((n) => (base.packs.some((p) => 'pack:' + p.slug === n) ? bundle(n, next, base, stage).catch(() => null) : (gone.push(n), null))));
        if (held.variants && next.variants !== old.variants) await withVariants((d) => d.refresh(next)).catch(() => null);
        // Everything arrived and checked: store the new files, then the root that points at them.
        for (const [n, h, d] of stage) await keep(n, h, d);
        root = { data: next, etag: res.headers?.get?.('etag') || null, at: now() };
        // Packs gone from the catalog and language files no view uses any more leave the device.
        const keepLangs = Object.values(langs);
        for (const n of [...gone, ...heldOf('lang:').filter((k) => !keepLangs.includes(k.slice(5)))]) await forget(n);
        await saveRoot();
        authErr = null;
        nextTry = 0;
        if (nextW) { applyWithdrawn(nextW, next.withdrawn); await cleanWithdrawn(); }
        for (const v of views) v.lang = langs[langIn(next, v.pref)] || langIn(next, v.pref);
        // A 200 means a new root (unchanged ones answer 304): components redraw.
        if (old.base) emit({ type: 'update', withdrawn: Boolean(nextW) });
        return true;
      } catch {
        return fail();
      }
    });
  }

  const stale = () => {
    const age = now() - (root?.at || 0);
    return age < 0 || age > interval;
  };
  const loaded = (async () => {
    const [r, w] = await Promise.all([store.get('root'), store.get('withdrawn')]);
    if (isObj(r?.data) && r.data.v === FORMAT) {
      root = { data: r.data, etag: r.etag || null, at: Number(r.at) || 0 };
      held = isObj(r.held) ? r.held : {};
      for (const v of views) v.lang = langIn(root.data, v.pref);
    }
    if (w) applyWithdrawn(w.data, w.h || null);
  })();

  // The withdrawal list we hold must match the root; fetched only once the client is actually used (DELIVERY §7.1).
  async function syncWithdrawn(notify) {
    if (!root?.data.withdrawn || withdrawnHash === root.data.withdrawn) return;
    try {
      applyWithdrawn(await bundle('withdrawn'), root.data.withdrawn);
      await cleanWithdrawn();
      if (notify) emit({ type: 'update', withdrawn: true });
    } catch { /* keep last known withdrawals */ }
  }

  // Every read goes through here: no network until the catalog is first used, then at most once a day.
  async function ready() {
    if (!appId) {
      if (!dev) throw err('APP_ID_REQUIRED', CONSOLE_URL);
      if (!devWarned) {
        devWarned = true;
        console.warn('[kwayri] no appId', CONSOLE_URL);
      }
    }
    await loaded;
    used = true;
    if (canCheck()) {
      const p = check();
      if (!root || authErr) await p;
    }
    if (authErr) throw err(authErr, CONSOLE_URL);
    if (!root) throw err('NETWORK', 'catalog');
    await syncWithdrawn();
    return root.data;
  }

  const stopForeground = env.onForeground(() => {
    if (!used) return;
    // Views that follow the device language redraw in the new one; the language file itself is fetched only where it is read (search, picker).
    for (const v of views) {
      const before = v.lang;
      if (root) v.lang = langIn(root.data, v.pref);
      if (v.lang !== before) emit({ type: 'update', lang: v.lang }, v);
    }
    if (canCheck()) check();
  });

  // ---- variants (docs/CACHE.md §10): the manifest code (./variant-data.js) arrives with the first variant read.
  const cache = { where, bundle, forget, heldOf, hostOf, ready, isWithdrawn, held: () => held, gone: (id) => withdrawn.variants.has(id) };
  // `fn` runs with the variant code; `none` is the answer when that code cannot be had (offline before its first use).
  const withVariants = (fn, none) => import('./variant-data.js').then((m) => fn(m.variantData(cache)), () => none);
  // Motion is opt-in (docs/ASSET.md §1): only `{ motion: 'include' }` reads the motion-only variant files and adds the
  // official motion to `files`; the default path never loads them.
  const motionOf = (sticker, motion) => (wantsMotion(motion) ? withVariants((d) => d.motion(sticker), 'include') : null);
  // The ranking code (./query.js): asked for with the first language-file read (picker, search) so a search after going
  // offline still finds it; a failed load is a NETWORK error and is tried again next time.
  let ranking;
  const queryCode = () => (ranking ||= import('./query.js').catch((e) => { ranking = null; throw err('NETWORK', 'query', { cause: e }); }));

  // ---- recent stickers (device only, one list for every view)
  const recentList = async () => (recent ||= (await store.get('recent:sticker'))?.data || []);
  async function saveRecent(list) {
    recent = list;
    await store.set('recent:sticker', { data: list });
    emit({ type: 'recent' });
  }

  // What every view shares: the catalog check, caches, images, variants and recent stickers.
  const shared = {
    recent: async () => { await loaded; return (await recentList()).filter((id) => !isWithdrawn(id)); },
    variants: (id, opts) => withVariants((d) => d.list(String(id), opts), []),
    variant: (id, variantId) => withVariants((d) => d.variant(String(id), variantId), null),
    /** Picks the animation to send (docs/ASSET.md §6.1). Store the result with the message. Never throws. */
    resolveVariant: (id, opts) => withVariants((d) => d.resolve(String(id), opts), null),
    async remember(id) {
      const list = await recentList();
      await saveRecent([id, ...list.filter((x) => x !== id)].slice(0, RECENT_MAX));
    },
  };
  const collectionOf = (p, file) => ({
    id: p.slug,
    name: file?.packs?.[p.slug] || p.slug,
    cover: fileOf(p.cover, p.slug, files())?.url || null,
    count: p.count,
    animated: Boolean(p.animated),
    publishedAt: p.publishedAt,
  });
  const base = async () => { await ready(); return bundle('base'); };

  // A language view (R46): the client createClient returns is the first; clientForLang() makes more over the same cache.
  // `extra`: every override from the first client down to this view, so a view made from a view keeps them all (R4-01).
  // `parentT` (undefined: make its own): the telemetry it inherits — its parent's, null when the parent opted out.
  function view(extra, parentT) {
    const o = { ...options, ...extra };
    const v = { pref: o.lang, ls: new Set() };
    v.lang = langIn(root?.data, v.pref);
    views.add(v);
    const main = !first;
    v.t = parentT === undefined ? createTelemetry({ origin, get lang() { return v.lang; }, key: o.key || null, env, project: appId }, o) : null;
    const telemetry = parentT ?? v.t;

    // The language file, following the chain; null when none can be had (titles fall back to ids, drawing still works).
    async function langFile() {
      v.reads = 1;
      queryCode().catch(() => {});
      const r = await ready();
      for (const code of languageChain(v.lang, langsOf(r))) {
        if (!r.langs[code]) continue;
        try { return await bundle('lang:' + code); } catch { /* next in the chain */ }
      }
      // Offline after a language change: any language file we still hold beats no titles and no search.
      for (const name of heldOf('lang:')) {
        const hit = await stored(name);
        if (hit) return hit.data;
      }
      return null;
    }
    const safeLang = () => langFile().catch(() => null);
    const ctxOf = (file, pack, detail, motion) => ({ origin: files(), site, lang: file, chain: languageChain(v.lang, langsOf(root.data)), pack, detail, motion });

    // get(): the whole Asset (keywords from the language file). draw(): pack detail only — titles from its per-language labels.
    async function full(id, words = true, motion = null) {
      await ready();
      const slug = packOf(id);
      const guard = () => { if (isWithdrawn(id)) throw err('WITHDRAWN', id); };
      guard();
      // A sticker from a pack newer than the catalog on this device (sent from a fresher one): check again, at most every 10 minutes.
      if (!packRow(await base(), slug) && now() - root.at > 6e5 && now() >= nextTry) await check();
      guard();
      const [b, detail, file] = await Promise.all([base(), bundle('pack:' + slug), words ? safeLang() : null]).catch((e) => { guard(); throw e; });
      guard();
      const sticker = detail.stickers.find((s) => s.id === id);
      if (!sticker) throw err('NOT_FOUND', id);
      return toAsset(sticker, ctxOf(file, packRow(b, slug), detail, await motionOf(sticker, motion)));
    }

    // Drawing never loads the ranking code (see queryCode).
    async function search(q, { emotion, limit = 48, offset = 0 } = {}) {
      const [b, file, { query }] = await Promise.all([base(), langFile(), queryCode()]);
      return query(b.stickers.filter((row) => !isWithdrawn(row.id)), file, q, emotion)
        .slice(offset, offset + limit).map((row) => toAsset(row, ctxOf(file, packRow(b, packOf(row.id)))));
    }

    const stickers = {
      ...shared,
      get: (id, { motion } = {}) => full(String(id), true, motion),
      search,
      async collections() {
        const [b, file] = await Promise.all([base(), safeLang()]);
        return b.packs.filter((p) => !withdrawn.packs.has(p.slug)).map((p) => collectionOf(p, file));
      },
      async collection(id, { motion } = {}) {
        const slug = String(id);
        await ready();
        if (withdrawn.packs.has(slug)) throw err('WITHDRAWN', slug);
        const [b, detail, file] = await Promise.all([base(), bundle('pack:' + slug), safeLang()]);
        const row = packRow(b, slug) || { slug };
        const live = detail.stickers.filter((s) => !isWithdrawn(s.id));
        const moving = await Promise.all(live.map((s) => motionOf(s, motion)));
        return { ...collectionOf(row, file), items: live.map((s, i) => toAsset(s, ctxOf(file, row, detail, moving[i]))) };
      },
      emotions: async () => ((await langFile())?.chips || []).map((c) => ({ id: c.id, label: c.label || c.id })),
      async prefetch(ids, { image = 'thumb' } = {}) {
        // Drawable Assets (no language file), then their pictures into the device cache.
        const assets = (await Promise.all([...new Set(ids)].map((id) => full(String(id), false, image === 'motion' && 'include').catch(() => 0)))).filter(Boolean);
        if (image && media) await Promise.all(assets.map((a) => { const f = a.files.find((x) => x.preset === image) || pickFile(a); return f && (media.warm || media.src)(f.url).catch(() => 0); }));
        return assets;
      },
    };

    return {
      get lang() { return v.lang; },
      origin,
      appId: appId || null,
      stickers,
      attribution: () => ({ ...ATTRIBUTION }),
      refresh: async () => {
        await loaded;
        used = true;
        if (now() < rateUntil) return false;
        nextTry = 0;
        failed.clear();
        return check();
      },
      subscribe(fn) {
        v.ls.add(fn);
        return () => v.ls.delete(fn);
      },
      isWithdrawn,
      telemetry,
      /** Usage signal hook (explicit select/copy/save). Records nothing unless created with { telemetry: true }. */
      signal: (type, data) => Boolean(telemetry?.record(type, { lang: v.lang, ...data })),
      /** A displayable address for an image. `fresh` gives a new address so an animation starts again from its first frame. */
      async image(url, { fresh = false } = {}) {
        const src = media ? await media.src(url) : url;
        if (!fresh) return src;
        if (src.startsWith('blob:')) {
          try { return URL.createObjectURL(await (await fetch(src)).blob()); } catch { /* fall through */ }
        }
        return `${src}${src.includes('?') ? '&' : '?'}r=${now()}`;
      },
      peekImage: (url) => media?.peek(url),
      // A drawable asset: base + one pack detail (~7KB), no language file.
      draw: (id) => full(String(id), false),
      ready: () => loaded,
      // clientForLang()/clientWith(): another view of this cache, or a separate client for another origin.
      // A view asking for its own telemetry setting or key makes its own; otherwise it shares this one (or this one's opt-out).
      [Symbol.for('kwayri.clone')](more) {
        const sameApp = !('appId' in more) || String(more.appId || '').trim() === appId;
        if ((!more.origin || trimSlash(more.origin) === origin) && sameApp) {
          return view({ ...extra, ...more }, 'telemetry' in more || 'key' in more ? undefined : telemetry);
        }
        const c = createClient(env, { ...o, ...more });
        kids.push(c);
        return c;
      },
      // The first client closes everything; another view stops only its own listeners and telemetry.
      close() {
        for (const x of main ? views : [v]) { x.ls.clear(); x.t?.close?.(); }
        if (main) { stopForeground?.(); kids.forEach((c) => c.close()); kids.length = 0; views.clear(); } else views.delete(v);
      },
    };
  }
  return (first = view({}));
}
