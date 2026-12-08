import { createClient } from './client.js';
import { nodeEnv } from './env-node.js';

export { ATTRIBUTION, pickFile, toAsset } from './asset.js';
export { KwayriError, STATIC_ORIGIN } from './client.js';
export { LANGUAGES, languageChain, matchLanguage } from './lang.js';
export { fold } from './search.js';
// Server and REST users: the API's picture codes (`f`) become addresses with these (docs/DELIVERY.md §2).
export { decodeMedia, mediaUrl } from './media-code.js';
export { chooseVariant, playFile, toVariant, withVariant } from './variants.js';

/** Creates a Kwayri client. Every option is optional. */
export function createKwayri(options) {
  return createClient(nodeEnv, options);
}

let shared;
let defaults = {};
/** Options for the shared client that components use without a provider. Call before the first sticker draws. */
export function configure(options) {
  for (const k in options) if (options[k] !== undefined) defaults[k] = options[k];
  shared?.close();
  shared = null;
}
/** The client used by components when no client or provider is given. */
export function defaultKwayri() {
  return (shared ||= createKwayri(defaults));
}

/** Picks the animation to send with a message (docs/ASSET.md §6.1): store the returned variantId with the message. */
export function resolveVariant(id, { client, ...options } = {}) {
  return (client || defaultKwayri()).stickers.resolveVariant(id, options);
}
