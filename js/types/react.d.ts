import type { CSSProperties, ReactElement, ReactNode } from 'react';
import type { Animate, Asset, KwayriClient, KwayriError, TelemetryOptions, Variant } from '@kwayri/stickers';

export interface KwayriProviderProps {
  client?: KwayriClient;
  appId?: string;
  lang?: string;
  origin?: string;
  apiKey?: string;
  telemetry?: boolean | TelemetryOptions;
  children?: ReactNode;
}
export function KwayriProvider(props: KwayriProviderProps): ReactElement;
export function useKwayri(): KwayriClient;

export function useSticker(id: string | null | undefined): { asset: Asset | null; status: 'loading' | 'ready' | 'withdrawn' | 'error'; error: KwayriError | null };
export function useStickerSearch(query: string, options?: { emotion?: string; limit?: number }): { results: Asset[]; status: 'idle' | 'loading' | 'ready' | 'error'; error: KwayriError | null };
/** The variant `animate` points to, or null (still picture). */
export function useVariant(id: string | null | undefined, animate?: Animate, by?: string): Variant | null;

export interface StickerMotionProps {
  /** Which motion: 'off' (default, still), 'best', 'random' or a variantId saved with a message. */
  animate?: Animate | boolean;
  /** Only motions by this creator. */
  by?: string;
  /** When it moves. Default 'visible'. */
  trigger?: 'visible' | 'hover' | 'press';
  /** 'loop' (default) or 1 — play once and stop. */
  repeat?: 'loop' | 1;
}

export interface KwayriStickerProps extends StickerMotionProps {
  id?: string;
  /** An Asset you already have (for example from a server-side search). */
  asset?: Asset;
  /** Drawn size in CSS pixels. Default 96. */
  size?: number;
  alt?: string;
  className?: string;
  style?: CSSProperties;
  onLoad?: (asset: Asset) => void;
  onError?: (error: KwayriError | Error) => void;
}
export function KwayriSticker(props: KwayriStickerProps): ReactElement;

export interface KwayriPickerProps {
  onSelect: (asset: Asset) => void;
  onError?: (error: Error) => void;
  lang?: string;
  /** Show the feeling chips. Default true. */
  emotions?: boolean;
  theme?: 'light' | 'dark' | 'auto';
  /** CSS height. Default 360px. */
  height?: number | string;
  className?: string;
  style?: CSSProperties;
}
export function KwayriPicker(props: KwayriPickerProps): ReactElement;

export interface KwayriVariantPickerProps {
  /** Sticker id. */
  id: string;
  onSelect: (choice: { stickerId: string; variantId: string | null }) => void;
  onError?: (error: Error) => void;
  /** Selected variantId (null = still). Leave out to let the row keep its own selection. */
  value?: string | null;
  by?: string;
  lang?: string;
  className?: string;
  style?: CSSProperties;
}
export function KwayriVariantPicker(props: KwayriVariantPickerProps): ReactElement;
