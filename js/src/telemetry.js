// Opt-in popularity telemetry (off by default); loads ./telemetry-core.js on demand.
export function createTelemetry(ctx, options) {
  const t = options?.telemetry;
  if (t !== true && t?.enabled !== true) return null;
  let e;
  let on = 1;
  let q = [];
  const ready = import('./telemetry-core.js').then((m) => {
    if (on >= 0) e = m.create(ctx, options, on ? q : null, on > 0);
    q = [];
  }, () => {});
  return {
    record(type, data) {
      if (on <= 0) return false;
      if (e) return e.record(type, data);
      if (type === 'render' && typeof document === 'undefined' && !(t.source || ctx?.source || ctx?.env?.source)) return false;
      q.push([type, data]);
      return true;
    },
    async flush(o) {
      if (on <= 0) return false;
      if (!e && !o?.keepalive) await ready;
      return on > 0 && e ? e.flush(o) : false;
    },
    setEnabled(v) {
      if (on < 0) return;
      on = v ? 1 : 0;
      if (!on) q = [];
      e?.setEnabled(!!on);
    },
    close() {
      on = -1;
      q = [];
      e?.close();
    },
  };
}
