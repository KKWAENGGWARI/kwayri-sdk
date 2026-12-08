// Shared per-language / per-override client reuse across DOM, React, RN and web components (S1, R46, R51).
// The base client makes the derived one (client.js `kwayri.clone`): another language is a view of the same client — one
// catalog check, cache, telemetry and recent list, only the language file differs; another origin is a separate client.
import { createKwayri, matchLanguage } from '@kwayri/stickers';

const CLONE = Symbol.for('kwayri.clone');
const pool = new WeakMap();

export function clientWith(base, overrides = {}) {
  const clean = {};
  for (const [k, v] of Object.entries(overrides)) if (v !== undefined) clean[k] = v;
  const keys = Object.keys(clean);
  if (!keys.length) return base;
  if (keys.length === 1 && 'lang' in clean) {
    const target = matchLanguage(clean.lang) || String(clean.lang).trim();
    if (!target || target === base?.lang) return base;
    clean.lang = target;
  }
  const cacheKey = keys.sort().map((k) => {
    const v = clean[k];
    return `${k}=${typeof v === 'object' && v ? JSON.stringify(v) : String(v)}`;
  }).join('|');
  let map = pool.get(base);
  if (!map) pool.set(base, (map = new Map()));
  if (!map.has(cacheKey)) {
    const clone = base?.[CLONE];
    const c = typeof clone === 'function' ? clone(clean) : createKwayri({ origin: base?.origin, ...clean });
    // A closed view leaves the pool: asking again gives a live one, not the closed one (R4-02).
    const close = c.close;
    c.close = () => { if (map.get(cacheKey) === c) map.delete(cacheKey); close.call(c); };
    map.set(cacheKey, c);
  }
  return map.get(cacheKey);
}

export function clientForLang(base, lang) {
  return lang ? clientWith(base, { lang }) : base;
}
