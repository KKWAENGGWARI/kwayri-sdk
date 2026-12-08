// Languages and the fallback chain (docs/ASSET.md §3). The catalog's own list (version.json `langs`) wins once known,
// so a language file published later is used without a new SDK; LANGUAGES covers the first run and the picker strings.
export const LANGUAGES = ['ko', 'en', 'ja', 'zh-Hans', 'zh-Hant', 'es', 'pt-BR', 'fr', 'de', 'id', 'th', 'vi'];

export function matchLanguage(tag, list = LANGUAGES) {
  if (!tag) return null;
  const low = String(tag).trim().toLowerCase().replace(/_/g, '-').replace(/^in(?=-|$)/, 'id');
  if (!low) return null;
  const exact = list.find((code) => code.toLowerCase() === low);
  if (exact) return exact;
  const zh = /^zh(?=-|$)/.test(low) && (/hant|tw|hk|mo/.test(low) ? 'zh-Hant' : 'zh-Hans');
  if (zh) return list.includes(zh) ? zh : null;
  if (/^pt(?=-|$)/.test(low) && list.includes('pt-BR')) return 'pt-BR';
  const base = low.split('-')[0];
  return list.find((code) => code.toLowerCase().split('-')[0] === base) || null;
}

export function pickLanguage(tags, list = LANGUAGES) {
  for (const tag of tags || []) {
    const found = matchLanguage(tag, list);
    if (found) return found;
  }
  return 'en';
}

export function languageChain(lang, list = LANGUAGES) {
  const first = matchLanguage(lang, list);
  return [...new Set(first ? [first, first.split('-')[0], 'en', 'ko'] : ['en', 'ko'])];
}

