import type { Asset } from '@kwayri/stickers';

/**
 * Registers <kwayri-sticker>, <kwayri-asset>, <kwayri-picker> and <kwayri-variant-picker> (done automatically on import).
 */
export function defineElements(registry?: CustomElementRegistry): void;

type KwayriSelect = CustomEvent<Asset | { stickerId: string; variantId: string | null }>;

declare global {
  /** From <kwayri-picker>: the Asset. From <kwayri-variant-picker>: { stickerId, variantId }. Bubbles to the document. */
  interface HTMLElementEventMap { 'kwayri-select': KwayriSelect }
  interface DocumentEventMap { 'kwayri-select': KwayriSelect }
}
