// Opaque media codes (docs/DELIVERY.md §2): catalog data carries a short code bound to its owner id
// (sticker id, or pack slug for covers and ZIPs) instead of an address. This turns it into a path; anything that does not fit gives null.
const EXT = [, 'webp', 'png', 'gif', 'json', 'zip'];
const b64Val = (c) => (c === 95 ? 63 : c > 96 ? c - 71 : c > 64 ? c - 65 : c > 47 ? c + 4 : 62);
export const hex = (b, from = 0, n = b.length) => [...b.slice(from, from + n)].map((x) => (x | 256).toString(16).slice(1)).join('');

export function decodeMedia(code, owner) {
  const o = String(owner ?? '');
  if (typeof code !== 'string' || !/^[a-z0-9_-]{1,100}$/.test(o) || !/^[\w-]{8,64}$/.test(code)) return null;
  let s = 0x811c9dc5;
  for (const ch of 'kw1:' + o) s = Math.imul(s ^ ch.charCodeAt(0), 0x01000193);
  const b = [];
  let acc = 0;
  let bits = 0;
  for (const ch of code) {
    acc = ((acc << 6) | b64Val(ch.charCodeAt(0))) & 0x3fff;
    bits += 6;
    if (bits >= 8) {
      bits -= 8;
      s ^= s << 13; s ^= s >>> 17; s ^= s << 5;
      b.push(((acc >> bits) ^ s) & 255);
    }
  }
  const n = b.length;
  let c = 0x5a;
  for (let i = 0; i < n - 1; i += 1) c = (((c << 1) | (c >> 7)) & 255) ^ b[i];
  if (c !== b[n - 1] || b[0] >> 5 !== 1) return null;
  const k = b[0] & 31;
  const h = hex(b, 1, 4);
  const pack = o.replace(/-\d+$/, '');
  const m = 'media/';
  if (n === 6 && k < 3) return `${m}${pack}/kwayri-${o}${['', '.s', '.m'][k]}.${h}.webp`;
  if (n === 6 && (k === 3 || k === 5)) return `${m}${o}/kwayri-${o}-${k === 3 ? `cover.${h}.webp` : `stickers.${h}.zip`}`;
  if (n === 9 && k === 4 && EXT[b[3]]) return `${m}${pack}/presets/kwayri-${o}.p${(b[1] << 8) | b[2]}.${hex(b, 4, 4)}.${EXT[b[3]]}`;
  if (n === 35 && k === 6 && EXT[b[1]]) return `${m}variants/${hex(b, 2, 32)}.${EXT[b[1]]}`;
  return null;
}

/** An absolute address for a code (or a legacy relative/absolute path) under `origin`; null when it does not decode. */
export function mediaUrl(ref, owner, origin) {
  if (typeof ref !== 'string' || !ref) return null;
  if (/^https?:\/\//i.test(ref)) return ref;
  const path = ref.includes('/') ? ref.replace(/^\/+/, '') : decodeMedia(ref, owner);
  return path && `${origin}/${path}`;
}
