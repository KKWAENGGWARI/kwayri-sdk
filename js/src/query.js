// One search over the base rows with one language file (docs/CACHE.md §6). Loaded on demand like telemetry:
// a device that only draws stickers never downloads the ranking code (the core stays within DESIGN.md §4).
import { fold, rank, wordsIn } from './search.js';

// Words are folded once per language file (kept on it under a symbol), not on every keystroke.
const F = Symbol();
const wordsOf = (file) => (row) => (file ? ((file[F] ||= {})[row.id] ||= wordsIn(file.stickers?.[row.id]).map(fold)) : []);

/** rows: base stickers still offered; file: the language file (or null); q: the typed words; emotion: a chip id. → ranked rows. */
export function query(rows, file, q, emotion) {
  const words = wordsOf(file);
  let found = q && String(q).trim() ? rank(rows, q, words, file?.packs, true) : null;
  if (emotion) {
    const chip = file?.chips?.find((c) => c.id === emotion);
    const byEmotion = chip ? rank(rows, chip.q || chip.label, words, file.packs, true) : [];
    if (found) {
      const allowed = new Set(byEmotion.map((r) => r.id));
      found = found.filter((r) => allowed.has(r.id));
    } else found = byEmotion;
  }
  return found || [];
}
