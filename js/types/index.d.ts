export type Language = 'ko' | 'en' | 'ja' | 'zh-Hans' | 'zh-Hant' | 'es' | 'pt-BR' | 'fr' | 'de' | 'id' | 'th' | 'vi';

export interface AssetFile {
  format: string;
  w: number;
  h: number;
  bytes: number | null;
  url: string;
  preset: 'original' | 'thumb' | 'motion' | 'once' | 'sheet' | 'poster' | (string & {});
}

export interface Attribution {
  text: string;
  url: string;
  html: string;
}

/** One animation of a sticker, made by Kwayri or a contributor. */
export interface Variant {
  id: string;
  stickerId: string;
  creatorId: string;
  creator: { id: string; handle: string | null; name: string | null };
  frameCount: number | null;
  fps: number | null;
  frameDurationsMs: number[] | null;
  durationMs: number | null;
  score7d: number;
  /** UTC epoch ms */
  publishedAt: number | null;
  files: {
    motion: AssetFile;
    once: AssetFile | null;
    sheet: (AssetFile & { frames: number | null; cols: number | null; json: string | null }) | null;
    poster: AssetFile | null;
  };
}

/** One sticker (later also songs and videos) — the same shape on every platform and from the API. */
export interface Asset {
  id: string;
  kind: 'sticker' | (string & {});
  collection: { id: string; name: string };
  title: string;
  keywords: string[];
  usage: string | null;
  /** The language the text is actually in (after fallback). */
  lang: Language;
  /** True when `files` carries a motion file — only when you asked for it with `{ motion: 'include' }`. */
  animated: boolean;
  /** A motion exists for this sticker and can be asked for (`{ motion: 'include' }`, or draw with `animate`). No address. */
  motionAvailable: boolean;
  /** Still files by default; the motion file only with `{ motion: 'include' }`. */
  files: AssetFile[];
  attribution: Attribution;
  license: { code: string; url: string };
  credentials: { c2pa: boolean; firstPublished: string | null };
  links: { page: string; embed: string; oembed: string };
  /** Set by withVariant(); null otherwise. */
  variant: Variant | null;
}

export interface Collection {
  id: string;
  name: string;
  cover: string | null;
  count: number;
  animated: boolean;
  publishedAt: string | null;
}

export interface Emotion {
  id: string;
  label: string;
}

/** 'off' draws the still picture; 'best' the most popular motion; 'random' any (not the previous one); or a variantId. */
export type Animate = 'off' | 'best' | 'random' | (string & {});

/** Any key-value store. Values are strings; methods may be async. */
export interface StorageAdapter {
  get(key: string): string | null | undefined | Promise<string | null | undefined>;
  set(key: string, value: string): void | Promise<void>;
  delete(key: string): void | Promise<void>;
}

export type TelemetrySignal = 'render' | 'copy' | 'save' | 'pick' | 'variant_pick' | 'select';

export interface TelemetryData {
  stickerId?: string;
  id?: string;
  variantId?: string | number | null;
  packId?: string;
  collection?: string;
  lang?: string;
  n?: number;
}

export interface TelemetryOptions {
  /** Opt in to sending anonymous usage signals. Default false. */
  enabled?: boolean;
  /** Optional registered project or app identifier. */
  project?: string;
  /** Signal source override (`web_sdk` in browsers, `native_sdk` in React Native). */
  source?: 'web_sdk' | 'native_sdk';
  /** Collection origin override. Default: client `origin` (https://stickers.kwayri.ai). */
  endpoint?: string;
  fetch?: typeof fetch;
  now?: () => number;
}

export interface KwayriTelemetry {
  record(type: TelemetrySignal, data?: TelemetryData): boolean;
  flush(options?: { keepalive?: boolean }): Promise<boolean>;
  setEnabled(enabled: boolean): void;
  close(): void;
}

export interface KwayriOptions {
  /** Content language. Default: the device language, else English. */
  lang?: string;
  /** Where catalog data and images come from. Default https://stickers.kwayri.ai (a dev server in development). */
  origin?: string;
  /** Your registered Kwayri App ID (`kw_app_…`) from https://platform.kwayri.ai/console (required in production; localhost/dev works without it). */
  appId?: string;
  /** Override development-mode detection (`true` allows running without `appId` with a console warning; `false` enforces `appId`). */
  dev?: boolean;
  /** Your optional platform API key (`kw_pk_…`), needed only for REST endpoints or signed usage signals. */
  key?: string;
  /** Public site used for page, embed and license links. Default https://stickers.kwayri.ai */
  site?: string;
  /** `false` keeps everything in memory only. */
  cache?: false | { storage?: StorageAdapter | null; dir?: string; images?: number; maxEntries?: number };
  /** How often to look for catalog updates, in ms (plus up to 10% per device). Default 24 hours; nothing is checked until stickers are first used. */
  refreshInterval?: number;
  /** Kept for compatibility; there is no timer — checks happen when stickers are used or the app comes back. */
  watch?: boolean;
  /** Opt in to anonymous usage signals so selections count toward popularity rankings and the default `best` animation. Default false. */
  telemetry?: boolean | TelemetryOptions;
  timeout?: number;
  fetch?: typeof fetch;
}

export interface SearchOptions {
  /** An Emotion id from `stickers.emotions()`. */
  emotion?: string;
  limit?: number;
  offset?: number;
}

export interface ResolveVariantOptions {
  animate?: Animate | boolean;
  /** With 'random': not this one again, when there is another choice. */
  previousVariantId?: string | null;
  /** Only this creator's motions. */
  by?: string;
  random?: () => number;
}

/** Motion is opt-in: leave it out for still pictures (default), 'include' to add the motion file to `files`. */
export interface MotionOptions {
  motion?: 'include' | 'exclude';
}

export interface KwayriClient {
  readonly lang: Language;
  readonly origin: string;
  readonly appId: string | null;
  readonly stickers: {
    get(id: string, options?: MotionOptions): Promise<Asset>;
    search(query: string, options?: SearchOptions): Promise<Asset[]>;
    collections(): Promise<Collection[]>;
    collection(id: string, options?: MotionOptions): Promise<Collection & { items: Asset[] }>;
    emotions(): Promise<Emotion[]>;
    /** Loads stickers (and by default their thumbnails) into the cache ahead of time. */
    prefetch(ids: string[], options?: { image?: 'thumb' | 'original' | 'motion' | false }): Promise<Asset[]>;
    /** Stickers chosen in the picker on this device, newest first. */
    recent(): Promise<string[]>;
    remember(id: string): Promise<void>;
    /** Published motions of a sticker, most popular first. */
    variants(id: string, options?: { by?: string }): Promise<Variant[]>;
    variant(id: string, variantId: string): Promise<Variant | null>;
    /** Decide once when sending, then store the variantId with the message. null = still picture. */
    resolveVariant(id: string, options?: ResolveVariantOptions): Promise<string | null>;
  };
  attribution(): Attribution;
  /** Checks for catalog updates now. Resolves true when the check succeeded (new or unchanged), false when it failed. */
  refresh(): Promise<boolean>;
  subscribe(listener: (event: { type: 'update' | 'recent'; withdrawn?: boolean; lang?: string }) => void): () => void;
  isWithdrawn(id: string): boolean;
  /** Active telemetry handle when enabled, or null when off. */
  readonly telemetry: KwayriTelemetry | null;
  /** Records an explicit usage signal (`copy`, `save`, `pick`, `variant_pick`, `render`). No-op unless telemetry is enabled. */
  signal(type: TelemetrySignal, data?: TelemetryData): boolean;
  /** A displayable address for an image URL (served from the device cache when possible). */
  image(url: string, options?: { fresh?: boolean }): Promise<string>;
  peekImage(url: string): string | undefined;
  /** A drawable Asset (one small pack file and the language file). */
  draw(id: string): Promise<Asset>;
  ready(): Promise<void>;
  close(): void;
}

export class KwayriError extends Error {
  code: 'NETWORK' | 'NOT_FOUND' | 'WITHDRAWN' | 'RATE_LIMITED' | 'APP_ID_REQUIRED' | 'APP_ID_INVALID' | 'APP_SUSPENDED' | 'APP_ORIGIN_DENIED' | (string & {});
  status?: number;
  retryAfter?: number;
}

export function createKwayri(options?: KwayriOptions): KwayriClient;
export function defaultKwayri(): KwayriClient;
/** Options for the shared client components use when there is no provider (call before the first sticker draws). */
export function configure(options: KwayriOptions): void;
/** Picks the motion to send with a message. Store the returned variantId with the message; null = still. */
export function resolveVariant(id: string, options?: ResolveVariantOptions & { client?: KwayriClient }): Promise<string | null>;
export function chooseVariant(variants: Variant[], options?: ResolveVariantOptions): string | null;
export function playFile(variant: Variant | null, options?: { repeat?: 'loop' | 1 | '1' }): AssetFile | null;
export function withVariant(asset: Asset, variant: Variant | null, site?: string): Asset;
export function toVariant(raw: object, stickerId: string, origin: string): Variant;
export function toAsset(input: object, context: object): Asset;
export function pickFile(asset: Asset, options?: { size?: number; scale?: number; animate?: boolean }): AssetFile | null;
export function matchLanguage(tag: string | null | undefined, list?: string[]): string | null;
export function languageChain(lang: string | null | undefined, list?: string[]): string[];
export function fold(text: string): string;
export const LANGUAGES: Language[];
export const ATTRIBUTION: Attribution;
export const STATIC_ORIGIN: string;
/** A picture code from the catalog or server API (`f`) and its owner id (sticker id, or pack slug for covers and ZIPs) → path, or null. */
export function decodeMedia(code: string, owner: string): string | null;
/** The absolute address for a code under `origin`, or null. */
export function mediaUrl(code: string, owner: string, origin: string): string | null;
