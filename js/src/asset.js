// Public catalog data -> Asset (docs/ASSET.md §2) and file choice (§4).
import { mediaUrl } from './media-code.js';
import { packOf } from './search.js';

export const STATIC_ORIGIN = 'https://stickers.kwayri.ai';
export const ATTRIBUTION = Object.freeze({
  text: 'AI sticker by Kwayri',
  url: 'https://kwayri.ai',
  html: '<a href="https://kwayri.ai">AI sticker by Kwayri</a>',
});

// Motion is opt-in (docs/ASSET.md §1, §2 rules 5–6): an Asset carries only still files unless the caller asked for
// motion ('include'). `motionAvailable` says a motion can be asked for (no address); `animated` says this Asset carries one.
export const isMotionFile = (f) => ['motion', 'once', 'sheet'].includes(f?.preset);
/** `motion` option → true only for 'include' (or true). Anything else is the still default. */
export const wantsMotion = (motion) => motion === true || motion === 'include';

/** One file entry: { f (code) | url, w, h, bytes, preset } → absolute, or null when it does not decode. */
export function fileOf(ref, owner, origin, preset = ref?.preset, size = null) {
  const url = mediaUrl(typeof ref === 'string' ? ref : ref?.f || ref?.url, owner, origin);
  if (!url) return null;
  const r = typeof ref === 'object' && ref ? ref : {};
  return { format: (/\.(\w+)(?:[?#].*)?$/.exec(url)?.[1] || 'webp').toLowerCase(), w: r.w ?? size, h: r.h ?? size, bytes: r.bytes ?? null, url, preset };
}

/**
 * input: a pack-detail sticker (A: has `files`) or a base row (B: { id, t, a }). (API items are already Assets-to-be: the server shapes them.)
 * context: { origin (files), site (pages), lang (the language file or null), chain (languages, for titles without it), pack (base pack row), detail (pack detail),
 *            motion (opt-in: 'include', or the motion file to add — from the sticker's official variant; omitted = still files only) }
 */
export function toAsset(input, context) {
  const { origin } = context;
  const site = context.site || origin;
  const id = String(input.id);
  const slug = packOf(id);
  const pack = context.pack || {};
  const detail = context.detail || {};
  const file = context.lang;
  const row = file?.stickers?.[id];
  const words = Array.isArray(row) ? row.slice(1).filter(Boolean) : [];
  // Without a language row (drawing only), the pack detail carries the title in every language: follow the chain.
  const own = !row && (context.chain || []).find((c) => input.label?.[c]);
  const title = row?.[0] || words[0] || (own && input.label[own]) || id;
  const lang = row ? file.from?.[id] || file.lang : own || 'ko';
  let files = (Array.isArray(input.files) ? input.files.map((f) => fileOf(f, id, origin)) : [fileOf(input.t, id, origin, 'thumb', 180)]).filter(Boolean);
  const motionAvailable = input.a === 1 || files.some(isMotionFile);
  const motion = context.motion;
  if (!motion?.url && !wantsMotion(motion)) files = files.filter((f) => !isMotionFile(f));
  else if (motion.url && !files.some(isMotionFile)) files.push({ ...motion, preset: 'motion' });
  const page = `${site}/s/${id}`;
  return {
    id,
    kind: 'sticker',
    collection: { id: slug, name: file?.packs?.[slug] || slug },
    title,
    keywords: words,
    usage: input.usage?.[lang] ?? null,
    lang,
    animated: files.some((f) => f.preset === 'motion'),
    motionAvailable,
    files,
    attribution: { ...ATTRIBUTION },
    license: { code: 'kwayri-stickers', url: detail.license || `${site}/license` },
    credentials: { c2pa: true, firstPublished: pack.publishedAt || detail.publishedAt || null },
    links: { page, embed: `${site}/embed/stickers/${id}`, oembed: `${site}/oembed?url=${encodeURIComponent(page)}` },
    variant: null,
  };
}

export function pickFile(asset, { size, scale = 1, animate = true } = {}) {
  const files = asset?.files || [];
  const motion = files.find((f) => f.preset === 'motion');
  if (animate && motion) return motion;
  // Display renditions only; platform presets (discord, telegram…) are for downloads.
  const still = files.filter((f) => f.preset === 'original' || f.preset === 'thumb').sort((a, b) => a.w - b.w);
  const last = still[still.length - 1];
  if (!last) return motion || null;
  return (size ? still.find((f) => f.w >= Math.ceil(size * scale)) : still.find((f) => f.preset === 'original')) || last;
}

