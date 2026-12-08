import type { ReactElement } from 'react';
import type { ImageStyle, StyleProp, ViewStyle } from 'react-native';
import type { Asset, KwayriError } from '@kwayri/stickers';
import type { StickerMotionProps } from './react';

export { KwayriProvider, useKwayri, useSticker, useStickerSearch, useVariant, KwayriProviderProps, StickerMotionProps } from './react';

export interface KwayriStickerProps extends StickerMotionProps {
  id?: string;
  asset?: Asset;
  /** Drawn size in points. Default 96. */
  size?: number;
  alt?: string;
  style?: StyleProp<ImageStyle>;
  onLoad?: (asset: Asset) => void;
  onError?: (error: KwayriError | Error) => void;
}
/** On touch screens trigger="hover" behaves like "press". */
export function KwayriSticker(props: KwayriStickerProps): ReactElement;

export interface KwayriPickerProps {
  onSelect: (asset: Asset) => void;
  lang?: string;
  emotions?: boolean;
  theme?: 'light' | 'dark' | 'auto';
  /** Height in points, not counting bottomInset. Default 360. */
  height?: number;
  /** Extra bottom padding, e.g. the safe-area inset. */
  bottomInset?: number;
  style?: StyleProp<ViewStyle>;
}
export function KwayriPicker(props: KwayriPickerProps): ReactElement;

export interface KwayriVariantPickerProps {
  id: string;
  onSelect: (choice: { stickerId: string; variantId: string | null }) => void;
  value?: string | null;
  by?: string;
  lang?: string;
  /** Cell size in points. Default 64. */
  size?: number;
  style?: StyleProp<ViewStyle>;
}
export function KwayriVariantPicker(props: KwayriVariantPickerProps): ReactElement;
