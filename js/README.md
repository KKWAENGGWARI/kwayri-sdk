<p align="center">
  <img src="https://platform.kwayri.ai/sdk-media/kwayri-stickers-mark.png" width="64" height="64" alt="Kwayri Stickers icon">
</p>

<h1 align="center">@kwayri/stickers</h1>

<p align="center">
  <strong>1,700+ free static & animated stickers for the web, React, React Native, and Node.</strong><br>
  Pass a sticker id and it draws; open the picker and the chosen sticker comes back.<br>
  Try immediately on localhost — register a free App ID before shipping to production. Cached on device, works offline after the first view.
</p>

<p align="center">
  <a href="https://stickers.kwayri.ai/chat">Live Chat Demo</a> ·
  <a href="https://stickers.kwayri.ai">Browse Stickers</a> ·
  <a href="https://platform.kwayri.ai">Platform Docs</a> ·
  <a href="https://www.npmjs.com/package/@kwayri/stickers">npm</a>
</p>

<p align="center">
  <img src="https://platform.kwayri.ai/sdk-media/stickers-strip.gif" alt="Animated Kwayri stickers: koala with stars, fox blowing a kiss, party popper, trophy cheer, heart hug, and steaming fox" width="100%">
</p>

```sh
npm install @kwayri/stickers
```

~8 KB gzipped core · 0 dependencies · ESM & CommonJS · TypeScript types included · 12 picker languages built in · React 18+ and React Native 0.72+ are optional peers.

<p align="center">
  <img src="https://platform.kwayri.ai/sdk-media/picker-chat-demo.gif" alt="Live Kwayri sticker picker searching congrats on device and sending an animated sticker into chat" width="100%">
</p>

## React

```jsx
import { KwayriProvider, KwayriSticker, KwayriPicker } from '@kwayri/stickers/react';

export function Composer({ send }) {
  return (
    <KwayriProvider appId="kw_app_...">
      <KwayriSticker id="chamgireum-01-06" size={96} animate="best" />
      <KwayriPicker onSelect={(sticker) => send(sticker.id)} />
    </KwayriProvider>
  );
}
```

On `localhost` and debug builds, `appId` is optional so you can try stickers immediately. Before shipping to production, register your site or app in 30 seconds at [platform.kwayri.ai/console](https://platform.kwayri.ai/console) to get a free public `kw_app_…` ID (no API keys needed). The picker's code loads only when a picker is shown.

## React Native

```jsx
import { KwayriSticker, KwayriPicker } from '@kwayri/stickers/react-native';

<KwayriPicker onSelect={(sticker) => send(sticker.id)} height={320} bottomInset={insets.bottom} />
```

Install `@react-native-async-storage/async-storage` to keep the catalog across app restarts (it is picked up automatically). Images use the platform image cache. For animated stickers on Android, add Fresco's `animated-webp` module to your app.

## Web components (one script tag)

```html
<script src="https://platform.kwayri.ai/sdk/0.3.0/kwayri.js" data-app-id="kw_app_..."></script>
<kwayri-sticker sticker="chamgireum-01-06" size="96" animate="best"></kwayri-sticker>
<kwayri-asset sticker="aengkol-01-01"></kwayri-asset>   <!-- with the credit line -->
<kwayri-picker theme="auto"></kwayri-picker>
<script>
  document.addEventListener('kwayri-select', (event) => console.log(event.detail.id));
</script>
```

Or with a bundler: `import '@kwayri/stickers/element'`. Set your App ID, language, mirror, or opt-in telemetry for the whole page on the script tag (`data-app-id="kw_app_..."`, `data-lang="ja"`, `data-origin="https://your.mirror"`, `data-telemetry="on"`), or per element with `app-id`, `lang`, `origin`, `api-key`, `data-telemetry="on"`. `<kwayri-sticker>` also takes `animate`, `by`, `trigger`, `repeat`; `<kwayri-variant-picker sticker="…">` fires `kwayri-select` with `{ stickerId, variantId }`.

## Light & dark themes built in

`<KwayriPicker>` ships with `theme="light"`, `theme="dark"`, and `theme="auto"` plus CSS custom properties (`--kw-bg`, `--kw-fg`, `--kw-accent`, …), on-device search in 12 languages, emotion chips, character tabs, and a local recents tab.

<p align="center">
  <img src="https://platform.kwayri.ai/sdk-media/themes-preview.png" alt="Kwayri sticker picker in light and dark themes side by side" width="100%">
</p>

## Node and servers

```js
import { createKwayri } from '@kwayri/stickers';

const kwayri = createKwayri({ appId: 'kw_app_...', lang: 'en' });
const [first] = await kwayri.stickers.search('congrats', { limit: 10 });
console.log(first.title, first.files[0].url, first.attribution.text);
```

Works in React Server Components and route handlers. Pass the result to `<KwayriSticker asset={first} />` to render it on the server.

## Client

`createKwayri(options?)` — every option is optional:

| Option | |
|---|---|
| `appId` | your free public Kwayri App ID (`kw_app_…`) from [platform.kwayri.ai/console](https://platform.kwayri.ai/console); optional on `localhost` / dev, required in production |
| `dev` | override development-mode detection (`true` allows running without `appId` with a console warning; `false` enforces `appId`) |
| `lang` | content language (`ko en ja zh-Hans zh-Hant es pt-BR fr de id th vi`, plus any language the catalog adds later); default: the device language — read again when the app comes back — else `en` |
| `origin` | where data and images come from; default `https://stickers.kwayri.ai` (a dev server in development) |
| `key` | optional platform API key (`kw_pk_…`), needed only for REST endpoints or signed usage signals — sticker catalog reads never need an API key |
| `cache` | `false` for memory only, or `{ storage: { get, set, delete } }`, `{ dir }` (Node) |
| `refreshInterval` | ms between catalog checks (default 24 hours, a little later per device); nothing is fetched until stickers are first used. There is no background timer: checks happen when stickers are used or the app comes back. |
| `telemetry` | `true` or `{ enabled: true, project?, endpoint? }` opts in to anonymous usage signals so selections and usage count toward Kwayri Stickers popularity rankings and the default recommended animation (`best`). Off by default. |

`client.stickers`:

| | |
|---|---|
| `get(id, { motion })` | one Asset — still files only; `motion: 'include'` adds the animated file when `motionAvailable` |
| `search(query, { emotion, limit, offset })` | Assets (thumbnails), best match first — the same ranking as stickers.kwayri.ai |
| `collections()` / `collection(id, { motion })` | packs, and one pack with its stickers (still unless `motion: 'include'`) |
| `emotions()` | feeling chips `{ id, label }` for `search('', { emotion })` |
| `prefetch(ids, { image })` | warm the cache |
| `recent()` / `remember(id)` | stickers chosen on this device |
| `variants(id, { by })` / `variant(id, variantId)` | a sticker's motions, most popular first |
| `resolveVariant(id, { animate, previousVariantId, by })` | the motion to send with a message — store the result |

Also: `client.refresh()`, `client.subscribe(fn)`, `client.signal('copy' | 'save' | 'pick' | 'variant_pick', data)`, `client.attribution()`, `client.close()`, and the helpers `pickFile`, `toAsset`, `resolveVariant`, `withVariant`. `configure(options)` sets the options of the shared client that components use when there is no provider.
Errors are `KwayriError` with `code`: `NETWORK` (only before the first catalog ever arrived), `NOT_FOUND`, `WITHDRAWN`, `APP_ID_REQUIRED`, `APP_ID_INVALID`, `APP_SUSPENDED`, `APP_ORIGIN_DENIED`.

## Components

`<KwayriSticker>` — `id` or `asset`, `size` (default 96), `alt`, `animate` (`off` · `best` · `random` · a variant id), `by`, `trigger` (`visible` · `hover` · `press`), `repeat` (`loop` · `1`), `onLoad`, `onError`.

`<KwayriPicker>` — `onSelect(asset)`, `lang`, `emotions`, `theme` (`light` · `dark` · `auto`), `height`; React Native adds `bottomInset`. Colors are CSS custom properties (`--kw-bg`, `--kw-fg`, `--kw-accent`, …).

`<KwayriVariantPicker>` — `id`, `onSelect({ stickerId, variantId })`, `value`, `by`.

Hooks: `useSticker(id)`, `useStickerSearch(query, options)`, `useVariant(id, animate, by)`, `useKwayri()`.

## How data reaches the device

Once a day, at most, the client asks for one tiny version file (an ETag check, usually answered `304`). When something changed it downloads only what changed: one language-neutral list, the language file for this device, and the packs you have opened. Search runs on the device. Every file is checked against the hash in its name before it replaces the copy you have; a failed or partial download, an outage, a full disk or no network leaves the last good copy in place — your app never waits on us or breaks because of us. Image addresses are not in the data: the SDK builds them.

## Credit and license

The picker always shows "AI sticker by Kwayri". When you show single stickers, credit `AI sticker by Kwayri` (https://kwayri.ai) on your about or credits screen.

The package is MIT licensed. The stickers have their own terms — free to use, merchandise and mascots included, as long as kwayri.ai is visible: https://stickers.kwayri.ai/license
