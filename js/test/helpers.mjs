// Test helpers: an in-memory fetch over the fixture catalog, an HTTP server for the same files, and a memory storage.
import { readFileSync, existsSync } from 'node:fs';
import { createServer } from 'node:http';
import { createHash } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import path from 'node:path';

export const FIXTURES = fileURLToPath(new URL('./fixtures/', import.meta.url));
export const ORIGIN = 'https://stickers.test';

function body(pathname, overrides) {
  if (overrides?.[pathname] !== undefined) return overrides[pathname];
  const rel = decodeURIComponent(pathname).replace(/^\/+/, '');
  // KWAYRI_MEDIA_ROOT (for screenshots) serves the real pictures when they exist there.
  if (rel.startsWith('media/') && process.env.KWAYRI_MEDIA_ROOT && existsSync(path.join(process.env.KWAYRI_MEDIA_ROOT, rel))) return readFileSync(path.join(process.env.KWAYRI_MEDIA_ROOT, rel));
  if (rel.startsWith('media/')) return readFileSync(path.join(FIXTURES, /\.m\.|\.o\.|variants\//.test(rel) ? 'media-motion.webp' : 'media-still.webp'));
  const file = path.join(FIXTURES, rel);
  return existsSync(file) ? readFileSync(file) : null;
}

/**
 * fetch over the fixtures. state.offline makes every call fail; state.log collects requested paths (with query);
 * state.status[path] answers that status; state.hang (a Set of paths) sends headers then never ends the body
 * (until the request is aborted). version.json carries an ETag and answers 304 to a matching If-None-Match.
 */
export function fixtureFetch(state = {}) {
  state.log ||= [];
  return async (url, init = {}) => {
    const u = new URL(url);
    state.log.push(u.pathname + u.search);
    if (state.offline) throw new TypeError('fetch failed');
    const status = state.status?.[u.pathname];
    if (status) return new Response(status === 429 ? '' : '{"error":"X"}', { status, headers: status === 429 ? { 'retry-after': '120' } : {} });
    if (state.hang?.has(u.pathname)) {
      const stream = new ReadableStream({ start(c) { c.enqueue(new TextEncoder().encode('{"v":')); init.signal?.addEventListener('abort', () => c.error(new DOMException('aborted', 'AbortError'))); } });
      return new Response(stream, { status: 200 });
    }
    const data = body(u.pathname, state.overrides);
    if (data == null) return new Response('{"error":"NOT_FOUND"}', { status: 404 });
    const bytes = typeof data === 'string' ? new TextEncoder().encode(data) : new Uint8Array(data);
    const headers = { 'content-type': u.pathname.endsWith('.json') ? 'application/json' : 'image/webp' };
    if (u.pathname === '/data/version.json') {
      headers.etag = '"' + createHash('sha256').update(bytes).digest('hex').slice(0, 20) + '"';
      if (init.headers?.['If-None-Match'] === headers.etag) return new Response(null, { status: 304, headers });
    }
    return new Response(bytes, { status: 200, headers });
  };
}

export function memoryStorage() {
  const map = new Map();
  return { map, get: (k) => map.get(k) ?? null, set: (k, v) => { map.set(k, v); }, delete: (k) => { map.delete(k); } };
}

/** Serves the fixtures (and extra roots) over HTTP with CORS. */
export function serve({ roots = {}, state = {} } = {}) {
  state.log ||= [];
  const server = createServer((req, res) => {
    const u = new URL(req.url, 'http://x');
    state.log.push(u.pathname + u.search);
    if (state.handle && state.handle(req, res, u)) return;
    // "offline" cuts data and images only; the page and script stay reachable (an app shell already on the device).
    const type = (p) => (p.endsWith('.html') ? 'text/html' : p.endsWith('.js') ? 'text/javascript' : p.endsWith('.json') ? 'application/json' : 'image/webp');
    if (state.overrides?.[u.pathname] !== undefined && !u.pathname.startsWith('/data/') && !u.pathname.startsWith('/media/')) {
      res.writeHead(200, { 'content-type': type(u.pathname) });
      return res.end(state.overrides[u.pathname]);
    }
    for (const [prefix, dir] of Object.entries(roots)) {
      if (u.pathname.startsWith(prefix)) {
        const file = path.join(dir, u.pathname.slice(prefix.length));
        if (existsSync(file)) {
          res.writeHead(200, { 'content-type': type(file), 'access-control-allow-origin': '*' });
          return res.end(readFileSync(file));
        }
      }
    }
    if (state.offline) { req.socket.destroy(); return; }
    const data = body(u.pathname, state.overrides);
    if (data == null) { res.writeHead(404, { 'access-control-allow-origin': '*' }); return res.end(); }
    const immutable = u.pathname.startsWith('/media/') || u.pathname.startsWith('/data/variants/') || /^\/data\/(b\.|l\/|p\/)/.test(u.pathname);
    res.writeHead(200, { 'content-type': type(u.pathname), 'access-control-allow-origin': '*', 'cache-control': immutable ? 'public, max-age=31536000, immutable' : 'no-cache' });
    res.end(data);
  });
  return new Promise((resolve) => server.listen(0, '127.0.0.1', () => resolve({ server, state, origin: `http://127.0.0.1:${server.address().port}`, close: () => new Promise((r) => { server.closeAllConnections?.(); server.close(r); }) })));
}

export const tick = (ms = 0) => new Promise((r) => setTimeout(r, ms));
