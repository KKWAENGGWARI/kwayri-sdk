// Browser: IndexedDB for data, Cache Storage for images (docs/CACHE.md §3).
import { LRU } from './lru.js';

function indexedStorage() {
  if (typeof indexedDB === 'undefined') return null;
  let db;
  const done = (ev, res = ev) => new Promise((y, n) => {
    ev.onsuccess = ev.oncomplete = () => y(res.result);
    ev.onerror = ev.onabort = () => n(ev.error);
  });
  const open = () => (db ||= (() => {
    const req = indexedDB.open('kwayri', 1);
    req.onupgradeneeded = () => req.result.createObjectStore('kv');
    return done(req);
  })());
  const run = (mode, fn) => open().then((d) => {
    const tx = d.transaction('kv', mode);
    return done(tx, fn(tx.objectStore('kv')));
  });
  return {
    get: (k) => run('readonly', (s) => s.get(k)).then((v) => v ?? null),
    set: (k, v) => run('readwrite', (s) => s.put(v, k)),
    delete: (k) => run('readwrite', (s) => s.delete(k)),
  };
}

function mediaCache({ images = 200, maxEntries = 2000 } = {}) {
  const urls = LRU(images, (objectUrl) => URL.revokeObjectURL(objectUrl));
  const loading = new Map();
  const usable = typeof caches !== 'undefined' && typeof URL.createObjectURL === 'function';
  let writes = 0;
  async function load(url) {
    const cache = await caches.open('kwayri-media-v1');
    let res = await cache.match(url);
    if (!res) {
      // A body that never ends must not hold every later draw of this picture: 15 s, then the plain URL.
      res = await fetch(url, { mode: 'cors', signal: AbortSignal.timeout?.(15e3) });
      if (!res.ok) throw new Error(String(res.status));
      await cache.put(url, res.clone());
      if (++writes % 50 === 0) {
        cache.keys().then((keys) => Promise.all(keys.slice(0, Math.max(0, keys.length - maxEntries)).map((req) => cache.delete(req)))).catch(() => {});
      }
    }
    const objectUrl = URL.createObjectURL(await res.blob());
    urls.set(url, objectUrl);
    return objectUrl;
  }

  return {
    peek: (url) => urls.get(url),
    async src(url) {
      if (!usable) return url;
      const hit = urls.get(url);
      if (hit) return hit;
      // Anything unusual (opaque origin, quota, offline miss) falls back to the plain URL.
      if (!loading.has(url)) loading.set(url, load(url).catch(() => url).finally(() => loading.delete(url)));
      return loading.get(url);
    },
  };
}

export const webEnv = {
  revalidates: true, // the browser revalidates version.json with its own ETag (cache: 'no-cache'); a manual If-None-Match would add a CORS preflight
  isDev: () => typeof location === 'undefined' || /(^|\.)localhost$|^($|127\.0\.0\.1|\[::1\])$/i.test(location.hostname),
  storage: (options) => (options.storage === undefined ? indexedStorage() : options.storage),
  media: mediaCache,
  languages: () => (typeof navigator !== 'undefined' ? navigator.languages || [navigator.language] : []),
  onForeground(fn) {
    if (typeof document === 'undefined') return () => {};
    const listener = () => { if (document.visibilityState === 'visible') fn(); };
    document.addEventListener('visibilitychange', listener);
    return () => document.removeEventListener('visibilitychange', listener);
  },
};
