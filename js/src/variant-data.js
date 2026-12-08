// Variant manifests (docs/CACHE.md §10): immutable, hash-named files. Loaded on demand like the search ranking: only a
// device that animates stickers, opens a variant picker or asks for motion downloads this code (DESIGN.md §4).
import { chooseVariant, toVariant } from './variants.js';

/** c: the client's cache (client.js) — where, bundle, forget, heldOf, held(), hostOf, ready, isWithdrawn, gone(variantId). */
export function variantData(c) {
  // Always a promise: a catalog without a variant index (new mirror, dev server, no variants yet) answers null.
  const index = async (r) => (c.where('variants', r) ? c.bundle('variants', r, null, true) : null);
  async function list(stickerId, { by } = {}) {
    const r = await c.ready();
    if (c.isWithdrawn(stickerId)) return [];
    const idx = await index(r).catch(() => null);
    const m = idx?.stickers?.[stickerId] ? await c.bundle('variant:' + stickerId, r, idx).catch(() => null) : null;
    return (m?.variants || []).map((v) => toVariant(v, stickerId, c.hostOf(r)))
      .filter((v) => v.files.motion && !c.gone(v.id) && (!by || v.creatorId === by));
  }
  return {
    list,
    // In the daily check, when this device holds variant data: follow the new index, drop what it no longer lists.
    async refresh(r) {
      const idx = await index(r);
      if (!idx) await c.forget('variants');
      for (const name of c.heldOf('variant:')) {
        const entry = idx?.stickers?.[name.slice(8)];
        if (!entry) await c.forget(name);
        else if (c.held()[name] !== entry.manifest) await c.bundle(name, r, idx, true).catch(() => null);
      }
    },
    async variant(stickerId, variantId) {
      if (!variantId || c.gone(variantId)) return null;
      return (await list(stickerId)).find((v) => v.id === variantId) || null;
    },
    /** docs/ASSET.md §6.1. Never throws. */
    async resolve(stickerId, { animate = 'best', previousVariantId, by, random } = {}) {
      if (!animate || animate === 'off') return null;
      return chooseVariant(await list(stickerId).catch(() => []), { animate, previousVariantId, by, random });
    },
    // Motion opt-in (docs/ASSET.md §1): the official motion (k-<id>, the same file the API adds). A sticker without the
    // a:1 mark keeps whatever motion its (older) pack detail carried.
    async motion(sticker) {
      if (sticker.a !== 1) return 'include';
      return (await list(sticker.id).catch(() => [])).find((v) => v.id === 'k-' + sticker.id)?.files.motion || 'include';
    },
  };
}
