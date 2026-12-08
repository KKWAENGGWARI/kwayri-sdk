// Keyword search (docs/CACHE.md §6) — the same ranking as stickers.kwayri.ai (the site imports this file).
export const fold = (text) => String(text).normalize('NFKC').toLowerCase();
export const packOf = (id) => String(id).replace(/-\d+$/, '');

const PUNCT = /[!?,.;:~…、。]+/g;
const cleanQuery = (query) => {
  const raw = fold(query).trim();
  if (!raw) return '';
  const cleaned = raw.replace(PUNCT, ' ').trim().replace(/\s+/g, ' ');
  return cleaned || raw;
};
const matchWord = (word, needle, spaced) => (
  word === needle ? 0
    : word.startsWith(needle) ? 1
      : word.includes(spaced) ? 2
        : word.includes(needle) ? 3
          : -1
);

/** The words a sticker is found by: a language-file row [title, ...keywords] → keywords, then the title, without repeats. */
export function wordsIn(entry) {
  if (!Array.isArray(entry)) return [];
  const words = [];
  const seen = new Set();
  for (const word of [...entry.slice(1), entry[0]]) {
    const key = word ? fold(word).trim() : '';
    if (key && !seen.has(key)) {
      seen.add(key);
      words.push(word);
    }
  }
  return words;
}

/** rows: base `stickers` (index order); words(row) → its word list (already folded when `folded`); names: { [packSlug]: pack name in that language }. */
export function rank(rows, query, words, names = {}, folded = false) {
  const needle = cleanQuery(query);
  if (!needle) return [];
  const spaced = ` ${needle}`;
  const tokens = needle.includes(' ') ? needle.split(' ') : null;
  const spacedTokens = tokens ? tokens.map((t) => ` ${t}`) : null;
  const scored = [];
  rows.forEach((row, order) => {
    const rawList = words(row);
    const list = folded ? rawList : rawList.map(fold);
    let best = Infinity;
    for (let i = 0; i < list.length; i += 1) {
      const r = matchWord(list[i], needle, spaced);
      if (r >= 0) best = Math.min(best, r * 100 + i);
    }
    let packName = null;
    const getPackName = () => (packName ??= fold(names[packOf(row.id)] || ''));
    if (best === Infinity && tokens) {
      let total = 0;
      let ok = true;
      for (let t = 0; t < tokens.length; t += 1) {
        const tok = tokens[t];
        const sp = spacedTokens[t];
        let tb = Infinity;
        for (let i = 0; i < list.length; i += 1) {
          const r = matchWord(list[i], tok, sp);
          if (r >= 0) tb = Math.min(tb, r * 10 + Math.min(i, 9));
        }
        if (tb === Infinity && getPackName().includes(tok)) tb = 40;
        if (tb === Infinity) { ok = false; break; }
        total += tb;
      }
      if (ok) best = 400 + Math.min(total, 99);
    }
    if (best === Infinity && getPackName().includes(needle)) best = 500;
    if (best !== Infinity) scored.push([best, order, row]);
  });
  return scored.sort((a, b) => a[0] - b[0] || a[1] - b[1]).map((entry) => entry[2]);
}
