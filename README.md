<p align="center">
  <img src="https://platform.kwayri.ai/sdk-media/kwayri-stickers-mark.png" width="64" height="64" alt="Kwayri Stickers icon">
</p>

<h1 align="center">Kwayri SDK</h1>

<p align="center">
  <strong>Put 1,700+ free static & animated Kwayri stickers in your app with one line.</strong><br>
  Pass a sticker id and it draws; open the picker and the chosen sticker comes back.<br>
  Works immediately on localhost &amp; debug builds — register a free App ID before shipping to production. Cached on device, works offline after the first view.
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

<p align="center">
  <img src="https://platform.kwayri.ai/sdk-media/picker-chat-demo.gif" alt="Live Kwayri sticker picker searching congrats on device and sending an animated sticker into chat" width="100%">
</p>

**Web — one script tag**

```html
<script src="https://platform.kwayri.ai/sdk/0.3.0/kwayri.js" data-app-id="kw_app_..."></script>
<kwayri-sticker sticker="chamgireum-01-06" animate="best"></kwayri-sticker>
<kwayri-picker></kwayri-picker>  <!-- fires "kwayri-select" with the chosen sticker -->
```

**React**

```jsx
import { KwayriProvider, KwayriSticker, KwayriPicker } from '@kwayri/stickers/react';

<KwayriProvider appId="kw_app_...">
  <KwayriSticker id="chamgireum-01-06" size={96} animate="best" />
  <KwayriPicker onSelect={(sticker) => send(sticker.id)} />
</KwayriProvider>
```

**React Native**

```jsx
import { KwayriProvider, KwayriSticker, KwayriPicker } from '@kwayri/stickers/react-native';

<KwayriProvider appId="kw_app_...">
  <KwayriSticker id="chamgireum-01-06" size={96} animate="best" />
  <KwayriPicker onSelect={(sticker) => send(sticker.id)} bottomInset={insets.bottom} />
</KwayriProvider>
```

**Node and servers**

```js
import { createKwayri } from '@kwayri/stickers';

const kwayri = createKwayri({ appId: 'kw_app_...', lang: 'en' });
const results = await kwayri.stickers.search('thank you');
```

**Android (Jetpack Compose)**

```kotlin
repositories { maven("https://platform.kwayri.ai/maven") }
dependencies { implementation("ai.kwayri:stickers:0.3.0") }

Kwayri.configure(KwayriConfig(appId = "kw_app_..."))
KwayriSticker(id = "chamgireum-01-06")
```

**iOS (SwiftUI)**

```swift
// Swift Package: https://github.com/KKWAENGGWARI/kwayri-sdk
import KwayriStickers

Kwayri.configure(KwayriConfig(appId: "kw_app_..."))
KwayriSticker(id: "chamgireum-01-06")
```

<p align="center">
  <img src="https://platform.kwayri.ai/sdk-media/themes-preview.png" alt="Kwayri sticker picker in light and dark themes side by side" width="100%">
</p>

## What you get

- **Draw by id.** Components pick the right file for the size and screen density, keep it in the device cache, and redraw when the catalog changes.
- **A picker people already know.** Search in 12 languages, feeling chips, a recent tab, one tab per character. Its wording is built in for `ko en ja zh-Hans zh-Hant es pt-BR fr de id th vi` and follows the device language.
- **Motions.** Stickers can have several animations, from Kwayri and from contributors. `animate="best"` plays the most popular one, `resolveVariant()` picks one to send with a chat message, and `<KwayriVariantPicker>` lets people choose.
- **Fast and light.** Nothing is fetched until stickers are used; then one tiny version file is checked at most once a day (usually `304`). Only changed files, only your device's language, search on the device. Images live at content-addressed URLs and are never re-checked. The JS core is about 8 KB gzipped.
- **Light on the network.** At most one tiny version check a day; only changed files, only your device's language; search on the device; the last good copy always keeps working offline.
- **Never blocked by us.** Every file is hash-checked before it replaces the copy on the device; outages, bad files, full disks and no network leave the last good copy working. Registering a free App ID (`kw_app_…`) at [Kwayri Platform](https://platform.kwayri.ai/console) identifies your app and records license agreement — no API keys or backend proxies needed for stickers.

More: [JavaScript reference](js/README.md) · [Reference: Asset, caching, motions](docs/reference.md)

## Credit

Every picker shows a small "AI sticker by Kwayri" line. When you show single stickers, add `AI sticker by Kwayri` (linking to https://kwayri.ai) to your app's about or credits screen.

## License

The SDK code is MIT licensed (see [LICENSE](LICENSE)). The stickers themselves are covered by their own terms — free to use, merchandise and mascots included, as long as kwayri.ai is visible: https://stickers.kwayri.ai/license
