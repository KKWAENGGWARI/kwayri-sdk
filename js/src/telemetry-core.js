// Shared popularity telemetry engine for the Kwayri SDK and official site.
// Batches signals in memory (2 min, 20 rows, or page hide / app background),
// prefetches one HMAC ticket on first signal, sends with credentials:'omit' and
// referrerPolicy:'no-referrer', and never blocks or throws.

import { LANGUAGES, matchLanguage } from './lang.js';

export const SUPPORTED_LANGS = LANGUAGES;
export const FLUSH_INTERVAL_MS = 120_000;
export const MAX_ROWS = 20;
export const MAX_BODY_BYTES = 8_192;
export const REQUEST_TIMEOUT_MS = 2_000;
export const TICKET_SAFETY_MARGIN_SEC = 15;
export const EXPOSURE_HOLD_MS = 1_000;
export const TICKET_BACKOFF_BASE_MS = 30_000;
export const TICKET_BACKOFF_MAX_MS = 3_600_000;

export const SITE_SIGNALS = new Set(['view', 'copy', 'embed_copy', 'save', 'zip', 'variant_pick']);
export const SDK_SIGNALS = new Set(['render', 'copy', 'save', 'pick', 'variant_pick']);

const SITE_ONCE = new Set(['view']);
const SDK_ONCE = new Set(['render']);
const utf8Len = (str) => (typeof TextEncoder === 'function' ? new TextEncoder().encode(str).length : str.length * 3);

function parseRetryAfterMs(res, nowMs) {
  const raw = res?.headers?.get?.('retry-after') ?? res?.headers?.['retry-after'];
  if (!raw) return 0;
  const sec = Number(raw);
  if (Number.isFinite(sec) && sec > 0) return sec * 1000;
  const at = Date.parse(String(raw));
  return Number.isFinite(at) && at > nowMs ? at - nowMs : 0;
}

export function normalizeLang(raw) {
  return matchLanguage(raw, SUPPORTED_LANGS) || 'und';
}

export function normalizeVariantId(raw) {
  if (raw === null || raw === undefined || raw === '' || raw === 0 || raw === '0') return 0;
  const s = String(raw).trim();
  return s && s !== '0' ? s : 0;
}

export function inferPackId(stickerId, packId, collection) {
  const direct = packId || collection;
  if (direct) return String(direct).trim();
  if (!stickerId) return '';
  return String(stickerId).trim().replace(/-\d+$/, '');
}

export function normalizeSignalInput(type, data = {}, { isSite = false, isNative = false } = {}) {
  const rawType = String(type || '').trim();
  if (!rawType) return null;
  const d = data && typeof data === 'object' ? data : {};
  let sid = rawType === 'zip' ? '' : String(d.stickerId ?? d.id ?? '').trim();
  let vid = rawType === 'zip' ? 0 : normalizeVariantId(d.variantId);
  let sig = rawType;

  if (!isSite) {
    if (sig === 'select') sig = vid !== 0 ? 'variant_pick' : 'pick';
    else if (sig === 'pick' && vid !== 0) sig = 'variant_pick';
    if (sig === 'render' && !isNative && typeof window === 'undefined' && typeof document === 'undefined') {
      return null;
    }
  }

  const allowed = isSite ? SITE_SIGNALS : SDK_SIGNALS;
  if (!allowed.has(sig)) return null;

  const pid = isSite ? String(d.packId || '').trim() : inferPackId(sid, d.packId, d.collection);
  if (sig === 'zip') {
    sid = '';
    vid = 0;
    if (!pid) return null;
  } else if (!sid || !pid) {
    return null;
  }
  if (sig === 'variant_pick' && vid === 0) return null;

  const n = Math.max(1, Math.trunc(Number(d.n) || 1));
  return { sig, sid, vid, pid, lang: d.lang || null, n };
}

export function createTelemetryEngine({
  baseUrl = 'https://stickers.kwayri.ai',
  source = 'web_sdk',
  project = '',
  fetcher = (...args) => globalThis.fetch(...args),
  now = () => Date.now(),
  getLang = () => 'und',
  intervalMs = FLUSH_INTERVAL_MS,
  maxRows = MAX_ROWS,
  timeoutMs = REQUEST_TIMEOUT_MS,
  enabled = true,
  attachLifecycle = typeof document !== 'undefined' && typeof window !== 'undefined',
  onBackground = null,
} = {}) {
  const isSite = source === 'site';
  const isNative = source === 'native_sdk';
  const onceSignals = isSite ? SITE_ONCE : SDK_ONCE;

  let isEnabled = Boolean(enabled);
  let closed = false;
  let stoppedByServer = false;
  let warnedStop = false;
  let gen = 0;
  let originBase = String(baseUrl || '').replace(/\/+$/, '');
  const projectCode = project ? String(project).trim() : '';
  const maxPending = Math.max(maxRows, maxRows * 10);

  const pending = new Map(); // key -> [stickerId, variantId, packId, langCode, signalCode, n]
  const seenOnce = new Set(); // stickerId|variantId (max once per screen / client lifetime)
  const tickPicks = new Map(); // sid|pid -> { key, prevCount } for same-tick pick -> variant_pick dedupe
  const tickVariantPicks = new Set(); // sid|pid for same-tick variant_pick -> pick dedupe
  let tickScheduled = false;
  let autoFlushScheduled = false;

  let timer = null;
  let ticket = null; // { token, exp }
  let ticketPromise = null;
  let ticketRetryAt = 0;
  let ticketFailures = 0;
  let flushPromise = null;

  const urlOf = (path) => `${originBase}${path}`;

  const clearTimer = () => {
    if (timer !== null) {
      clearTimeout(timer);
      timer = null;
    }
  };

  const resetTickDedupe = () => {
    tickPicks.clear();
    tickVariantPicks.clear();
    tickScheduled = false;
  };

  const scheduleTickCleanup = () => {
    if (tickScheduled) return;
    tickScheduled = true;
    queueMicrotask(resetTickDedupe);
  };

  const scheduleFlush = () => {
    if (timer !== null || !isEnabled || closed || stoppedByServer || pending.size === 0) return;
    const backoffLeft = Math.max(0, ticketRetryAt - now());
    const delay = pending.size >= maxRows && backoffLeft > 0 ? backoffLeft : Math.max(intervalMs, backoffLeft);
    timer = setTimeout(() => {
      timer = null;
      void flush({ keepalive: false });
    }, delay);
    timer?.unref?.();
  };

  async function timedFetch(url, init) {
    const ctrl = !init.keepalive && typeof AbortController === 'function' ? new AbortController() : null;
    const t = ctrl ? setTimeout(() => ctrl.abort(), timeoutMs) : null;
    t?.unref?.();
    try {
      return await fetcher(url, {
        ...init,
        credentials: 'omit',
        referrerPolicy: 'no-referrer',
        ...(ctrl ? { signal: ctrl.signal } : {}),
      });
    } finally {
      if (t !== null) clearTimeout(t);
    }
  }

  function hasFreshTicket() {
    if (!ticket?.token) return false;
    const nowSec = Math.floor(now() / 1000);
    return ticket.exp - nowSec > TICKET_SAFETY_MARGIN_SEC;
  }

  function ticketPayload() {
    if (isSite) return { source: 'site' };
    return projectCode ? { source, project: projectCode } : { source };
  }

  function backoffTicket(res) {
    ticketFailures += 1;
    const expMs = Math.min(TICKET_BACKOFF_MAX_MS, TICKET_BACKOFF_BASE_MS * (2 ** Math.min(10, ticketFailures - 1)));
    const raMs = res?.status === 429 ? parseRetryAfterMs(res, now()) : 0;
    ticketRetryAt = Math.max(ticketRetryAt, now() + (raMs > 0 ? Math.max(expMs, raMs) : expMs));
  }

  function stopOn403(code) {
    stoppedByServer = true;
    isEnabled = false;
    clearActiveState();
    if (!warnedStop) {
      warnedStop = true;
      console.warn(`[kwayri] telemetry disabled (${code || 403})`);
    }
  }

  function prefetchTicket() {
    if (!isEnabled || closed || stoppedByServer) return Promise.resolve(null);
    if (hasFreshTicket()) return Promise.resolve(ticket);
    if (now() < ticketRetryAt) return Promise.resolve(null);
    if (ticketPromise) return ticketPromise;
    const myGen = gen;
    const work = (async () => {
      try {
        const res = await timedFetch(urlOf('/v1/popularity/tickets'), {
          method: 'POST',
          headers: { 'content-type': 'application/json' },
          body: JSON.stringify(ticketPayload()),
        });
        if (!res) {
          if (isEnabled && !closed && !stoppedByServer && myGen === gen) backoffTicket(null);
          return null;
        }
        if (res.status === 403) {
          let errBody = null;
          try { errBody = await res.json(); } catch { /* ignore */ }
          const code = String(errBody?.error || errBody?.code || '');
          if (isEnabled && !closed && !stoppedByServer && myGen === gen) {
            if (!code || code === 'ORIGIN_OR_APP_REQUIRED' || code.startsWith('PROJECT_')) stopOn403(code);
            else backoffTicket(res);
          }
          return null;
        }
        if (!res.ok) {
          if (isEnabled && !closed && !stoppedByServer && myGen === gen) backoffTicket(res);
          return null;
        }
        const data = await res.json();
        if (!data?.ticket || !Number.isInteger(data?.exp)) {
          if (isEnabled && !closed && !stoppedByServer && myGen === gen) backoffTicket(res);
          return null;
        }
        if (!isEnabled || closed || stoppedByServer || myGen !== gen) return null;
        ticketFailures = 0;
        ticketRetryAt = 0;
        ticket = { token: String(data.ticket), exp: data.exp };
        return ticket;
      } catch {
        if (isEnabled && !closed && !stoppedByServer && myGen === gen) backoffTicket(null);
        return null;
      } finally {
        if (ticketPromise === work) ticketPromise = null;
      }
    })();
    ticketPromise = work;
    return work;
  }

  function takeTicket() {
    if (!hasFreshTicket()) return null;
    const t = ticket;
    ticket = null;
    return t;
  }

  function drainRows(ticketToken) {
    const out = [];
    const overhead = utf8Len(JSON.stringify({ v: 1, ticket: ticketToken, rows: [] }));
    let bytes = overhead;
    for (const [k, row] of pending.entries()) {
      const rowBytes = utf8Len(JSON.stringify(row)) + (out.length > 0 ? 1 : 0);
      if (out.length > 0 && bytes + rowBytes > MAX_BODY_BYTES) break;
      out.push(row);
      pending.delete(k);
      bytes += rowBytes;
      if (out.length >= maxRows) break;
    }
    return out;
  }

  async function postBatch(body, { keepalive, allowRetry = true }) {
    const init = {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body,
      ...(keepalive ? { keepalive: true } : {}),
    };
    try {
      const res = await timedFetch(urlOf('/v1/popularity/batches'), init);
      if (res && (res.status === 204 || res.ok)) return { ok: true, status: res.status };
      if (!keepalive && allowRetry && isEnabled && !closed && res && res.status >= 500) {
        const retry = await timedFetch(urlOf('/v1/popularity/batches'), init).catch(() => null);
        return { ok: Boolean(retry && (retry.status === 204 || retry.ok)), status: retry?.status || 0 };
      }
      return { ok: false, status: res?.status || 0 };
    } catch {
      if (!keepalive && allowRetry && isEnabled && !closed) {
        try {
          const retry = await timedFetch(urlOf('/v1/popularity/batches'), init);
          return { ok: Boolean(retry && (retry.status === 204 || retry.ok)), status: retry?.status || 0 };
        } catch {
          return { ok: false, status: 0 };
        }
      }
      return { ok: false, status: 0 };
    }
  }

  async function flush({ keepalive = false } = {}) {
    if (!isEnabled || closed || stoppedByServer || pending.size === 0) return false;
    clearTimer();

    if (keepalive) {
      const tok = takeTicket();
      if (!tok) return false;
      const rows = drainRows(tok.token);
      if (!rows.length) return false;
      const body = JSON.stringify({ v: 1, ticket: tok.token, rows });
      void postBatch(body, { keepalive: true, allowRetry: false });
      return true;
    }

    if (flushPromise) return flushPromise;
    const myGen = gen;
    const work = (async () => {
      let ok = false;
      try {
        let tok = takeTicket();
        if (!tok) {
          await prefetchTicket();
          tok = takeTicket();
        }
        if (!tok || !isEnabled || closed || stoppedByServer || myGen !== gen) return false;
        const rows = drainRows(tok.token);
        if (!rows.length) return false;
        const body = JSON.stringify({ v: 1, ticket: tok.token, rows });
        const result = await postBatch(body, { keepalive: false, allowRetry: true });
        if (result.status === 410 && isEnabled && !closed && !stoppedByServer && myGen === gen) {
          await prefetchTicket();
          const fresh = takeTicket();
          if (fresh && isEnabled && !closed && !stoppedByServer && myGen === gen) {
            const retryRes = await postBatch(
              JSON.stringify({ v: 1, ticket: fresh.token, rows }),
              { keepalive: false, allowRetry: false },
            );
            ok = retryRes.ok;
            return ok;
          }
        }
        ok = result.ok;
        return ok;
      } catch {
        return false;
      } finally {
        if (flushPromise === work) flushPromise = null;
        if (pending.size > 0 && isEnabled && !closed && !stoppedByServer) {
          const backedOff = now() < ticketRetryAt;
          if (!backedOff) void prefetchTicket();
          if (ok && pending.size >= maxRows && !backedOff && !autoFlushScheduled) {
            autoFlushScheduled = true;
            queueMicrotask(() => {
              autoFlushScheduled = false;
              if (pending.size >= maxRows && isEnabled && !closed && !stoppedByServer && now() >= ticketRetryAt) {
                void flush({ keepalive: false });
              }
            });
          } else {
            scheduleFlush();
          }
        }
      }
    })();
    flushPromise = work;
    return work;
  }

  function record(type, data = {}) {
    try {
      if (!isEnabled || closed || stoppedByServer) return false;
      const norm = normalizeSignalInput(type, data, { isSite, isNative });
      if (!norm) return false;
      const { sig, sid, vid, pid, lang, n } = norm;

      if (onceSignals.has(sig)) {
        const onceKey = `${sid}|${vid}`;
        if (seenOnce.has(onceKey)) return false;
        seenOnce.add(onceKey);
      }

      const pairKey = `${sid}|${pid}`;
      if (!isSite) {
        if (sig === 'pick' && tickVariantPicks.has(pairKey)) {
          return false;
        }
        if (sig === 'variant_pick') {
          const prior = tickPicks.get(pairKey);
          if (prior) {
            if (prior.prevCount <= 0) pending.delete(prior.key);
            else {
              const prevRow = pending.get(prior.key);
              if (prevRow) prevRow[5] = prior.prevCount;
            }
            tickPicks.delete(pairKey);
          }
          tickVariantPicks.add(pairKey);
          scheduleTickCleanup();
        }
      }

      const langCode = normalizeLang(lang || getLang());
      const cap = onceSignals.has(sig) ? 1 : 3;
      const key = `${sid}|${vid}|${pid}|${langCode}|${sig}`;
      const existing = pending.get(key);
      const prevCount = existing ? existing[5] : 0;

      if (!isSite && sig === 'pick') {
        if (!tickPicks.has(pairKey)) {
          tickPicks.set(pairKey, { key, prevCount });
          scheduleTickCleanup();
        }
      }

      if (existing) {
        existing[5] = Math.min(cap, existing[5] + n);
      } else {
        while (pending.size >= maxPending) {
          const oldest = pending.keys().next().value;
          if (oldest === undefined) break;
          pending.delete(oldest);
        }
        pending.set(key, [sid, vid, pid, langCode, sig, Math.min(cap, n)]);
      }

      const backedOff = now() < ticketRetryAt;
      if (!hasFreshTicket() && !backedOff) void prefetchTicket();
      if (pending.size >= maxRows && !backedOff) {
        if (!autoFlushScheduled) {
          autoFlushScheduled = true;
          queueMicrotask(() => {
            autoFlushScheduled = false;
            if (pending.size >= maxRows && isEnabled && !closed && !stoppedByServer && now() >= ticketRetryAt) {
              void flush({ keepalive: false });
            }
          });
        }
      } else {
        scheduleFlush();
      }
      return true;
    } catch {
      return false;
    }
  }

  function observeExposure(element, signal, { stickerId, packId, collection, variantId = 0, lang = null, delayMs = EXPOSURE_HOLD_MS } = {}) {
    if (!element || !stickerId || (isSite && !packId) || !isEnabled || closed) return undefined;
    if (typeof IntersectionObserver !== 'function') return undefined;
    let holdTimer = null;
    let recorded = false;
    let lastVisible = false;

    const cancel = () => {
      if (holdTimer !== null) {
        clearTimeout(holdTimer);
        holdTimer = null;
      }
    };

    const startHold = () => {
      if (holdTimer !== null || recorded || !isEnabled || closed) return;
      if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
      holdTimer = setTimeout(() => {
        holdTimer = null;
        if (recorded || !isEnabled || closed) return;
        if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
        recorded = true;
        record(signal, { stickerId, packId, collection, variantId, lang });
        stop();
      }, delayMs);
    };

    const onVis = () => {
      if (typeof document === 'undefined') return;
      if (document.visibilityState === 'hidden') cancel();
      else if (lastVisible) startHold();
    };

    const observer = new IntersectionObserver((entries) => {
      if (recorded) return;
      const entry = entries[entries.length - 1];
      lastVisible = Boolean(entry && entry.isIntersecting && entry.intersectionRatio >= 0.5);
      const visible = lastVisible && (typeof document === 'undefined' || document.visibilityState !== 'hidden');
      if (visible) startHold();
      else cancel();
    }, { threshold: [0, 0.5] });

    const stop = () => {
      cancel();
      observer.disconnect();
      if (typeof document !== 'undefined') document.removeEventListener('visibilitychange', onVis);
    };

    if (typeof document !== 'undefined') document.addEventListener('visibilitychange', onVis);
    observer.observe(element);
    return stop;
  }

  function clearActiveState() {
    gen += 1;
    clearTimer();
    pending.clear();
    resetTickDedupe();
    ticket = null;
    ticketPromise = null;
  }

  function setEnabled(next) {
    if (closed || stoppedByServer) return;
    isEnabled = Boolean(next);
    if (!isEnabled) clearActiveState();
    else {
      ticketFailures = 0;
      ticketRetryAt = 0;
    }
  }

  function configure(opts = {}) {
    if (opts.baseUrl !== undefined) originBase = String(opts.baseUrl || '').replace(/\/+$/, '');
    if (opts.enabled !== undefined) setEnabled(opts.enabled);
  }

  const onVisibilityChange = () => {
    if (typeof document !== 'undefined' && document.visibilityState === 'hidden') {
      void flush({ keepalive: true });
    }
  };
  const onPageHide = () => {
    void flush({ keepalive: true });
  };

  if (attachLifecycle) {
    document.addEventListener('visibilitychange', onVisibilityChange);
    window.addEventListener('pagehide', onPageHide);
  }
  const stopBackground = typeof onBackground === 'function' ? onBackground(() => { void flush({ keepalive: true }); }) : null;

  function close() {
    if (closed) return;
    closed = true;
    isEnabled = false;
    clearActiveState();
    seenOnce.clear();
    if (attachLifecycle) {
      document.removeEventListener('visibilitychange', onVisibilityChange);
      window.removeEventListener('pagehide', onPageHide);
    }
    stopBackground?.();
  }

  return {
    record,
    track: record,
    flush,
    setEnabled,
    close,
    destroy: close,
    configure,
    observeExposure,
    observeView: (el, opts) => observeExposure(el, 'view', opts),
    observeRender: (el, opts) => observeExposure(el, 'render', opts),
    pendingSize: () => pending.size,
    prefetchTicket,
  };
}

export { createSdkTelemetry as create };
export function createSdkTelemetry(ctx = {}, options = {}, initialQueue = null, initialEnabled = true) {
  const raw = options?.telemetry;
  const cfg = raw === true ? { enabled: true } : (raw && typeof raw === 'object' ? raw : null);
  if (!cfg || cfg.enabled !== true) return null;

  const baseUrl = String(cfg.endpoint || ctx.origin || 'https://stickers.kwayri.ai').replace(/\/+$/, '');
  const source = cfg.source || ctx.source || ctx.env?.source || 'web_sdk';
  const fetcher = cfg.fetch || ctx.fetch || options?.fetch || ((...args) => globalThis.fetch(...args));
  const now = cfg.now || ctx.now || options?.now || (() => Date.now());
  const attachLifecycle = cfg.attachLifecycle ?? (source !== 'native_sdk' && typeof document !== 'undefined' && typeof window !== 'undefined');

  const engine = createTelemetryEngine({
    baseUrl,
    source,
    project: cfg.project || ctx.project || '',
    fetcher,
    now,
    getLang: () => ctx.lang || 'und',
    intervalMs: cfg.intervalMs ?? FLUSH_INTERVAL_MS,
    maxRows: cfg.maxRows ?? MAX_ROWS,
    timeoutMs: cfg.timeoutMs ?? REQUEST_TIMEOUT_MS,
    enabled: Boolean(initialEnabled),
    attachLifecycle,
    onBackground: cfg.onBackground ?? ctx.onBackground ?? ctx.env?.onBackground ?? null,
  });
  if (initialEnabled && Array.isArray(initialQueue)) {
    for (const [type, data] of initialQueue) engine.record(type, data);
  }
  return engine;
}
