export function LRU(max, onEvict) {
  const m = new Map();
  const drop = (k) => {
    const v = m.get(k);
    if (m.delete(k)) onEvict?.(v, k);
  };
  return {
    has: (k) => m.has(k),
    get(k) {
      if (!m.has(k)) return undefined;
      const v = m.get(k);
      m.delete(k);
      m.set(k, v);
      return v;
    },
    set(k, v) {
      m.delete(k);
      m.set(k, v);
      while (m.size > max) drop(m.keys().next().value);
    },
    delete: drop,
  };
}
