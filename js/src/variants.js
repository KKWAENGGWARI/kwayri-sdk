// Variants: several animations of one sticker (docs/ASSET.md §6, docs/CACHE.md §10).
import { ATTRIBUTION, STATIC_ORIGIN, fileOf } from './asset.js';
import { mediaUrl } from './media-code.js';

export const bestOrder = (a, b) => (b.score7d || 0) - (a.score7d || 0) || (a.publishedAt || 0) - (b.publishedAt || 0) || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0);

/** A variant from a static manifest or the API, with absolute file URLs. */
export function toVariant(raw, stickerId, origin) {
  const files = raw.files || {};
  const creatorId = String(raw.creatorId ?? raw.creator?.id ?? '');
  const owner = String(raw.stickerId ?? stickerId);
  const vf = (k) => {
    const ref = files[k];
    const out = fileOf(ref, owner, origin, k, 360);
    if (out && k === 'sheet') Object.assign(out, { frames: ref.frames ?? null, cols: ref.cols ?? null, json: mediaUrl(ref.json || ref.jsonUrl, owner, origin) });
    return out;
  };
  return {
    id: String(raw.id),
    stickerId: owner,
    creatorId,
    creator: { id: creatorId, handle: raw.creator?.handle ?? null, name: raw.creator?.name ?? null },
    frameCount: raw.frameCount ?? null,
    fps: raw.fps ?? null,
    frameDurationsMs: raw.fps ? null : raw.frameDurationsMs ?? null,
    durationMs: raw.durationMs ?? null,
    score7d: raw.score7d ?? 0,
    publishedAt: typeof raw.publishedAt === 'string' ? Date.parse(raw.publishedAt) : raw.publishedAt ?? null,
    files: { motion: vf('motion'), once: vf('once'), sheet: vf('sheet'), poster: vf('poster') },
  };
}

/** docs/ASSET.md §6.1. `variants` are already filtered (published, not withdrawn) and in best order. */
export function chooseVariant(variants, { animate = 'best', previousVariantId, by, random = Math.random } = {}) {
  if (animate === false || animate == null || animate === 'off') return null;
  const pool = by ? variants.filter((v) => v.creatorId === by) : variants;
  if (animate === true || animate === 'best') return pool[0]?.id ?? null;
  if (animate === 'random') {
    if (!pool.length) return null;
    const choices = pool.length > 1 ? pool.filter((v) => v.id !== previousVariantId) : pool;
    return choices[Math.min(choices.length - 1, Math.floor(random() * choices.length))].id;
  }
  return pool.some((v) => v.id === animate) ? String(animate) : null;
}

/** The file to play: `once` for repeat=1 when there is one, otherwise the looping `motion`. */
export function playFile(variant, { repeat = 'loop' } = {}) {
  if (!variant) return null;
  return (String(repeat) === '1' && variant.files.once) || variant.files.motion;
}

/** An Asset carrying the chosen variant and the animation credit (docs/ASSET.md §6.4). */
export function withVariant(asset, variant, site = STATIC_ORIGIN) {
  if (!variant) return { ...asset, variant: null };
  if (variant.creatorId === 'kwayri' || variant.creator?.official) return { ...asset, variant, attribution: { ...ATTRIBUTION } };
  const h = variant.creator?.handle;
  const by = `Animation by ${h ? `@${h}` : 'a Kwayri animator'}`;
  return {
    ...asset,
    variant,
    attribution: {
      ...ATTRIBUTION,
      text: `${ATTRIBUTION.text} · ${by}`,
      html: `${ATTRIBUTION.html} · <a href="${h ? `${site}/@${h}` : site}">${by}</a>`,
    },
  };
}
