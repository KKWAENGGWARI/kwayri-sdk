# Reference

The same names and behavior on the web, React, React Native, Node, Android and iOS.

## Asset

Every sticker comes back as one object:

```jsonc
{
  "id": "aengkol-01-01",
  "kind": "sticker",
  "collection": { "id": "aengkol-01", "name": "Drama Queen Peacock" },
  "title": "Woohoo!",
  "keywords": ["yay", "so excited"],
  "usage": "When something exciting happens",   // or null
  "lang": "en",                                 // the language the text is in
  "animated": false,                            // true only when files carries the motion you asked for
  "motionAvailable": false,                     // a motion exists and can be asked for
  "files": [{ "format": "webp", "w": 360, "h": 360, "bytes": 23900, "url": "https://…", "preset": "original" }, …],
  "attribution": { "text": "AI sticker by Kwayri", "url": "https://kwayri.ai", "html": "<a …>" },
  "license": { "code": "kwayri-stickers", "url": "https://stickers.kwayri.ai/license" },
  "credentials": { "c2pa": true, "firstPublished": "2026-11-03T07:02:37.871Z" },
  "links": { "page": "https://stickers.kwayri.ai/s/aengkol-01-01", "embed": "…", "oembed": "…" },
  "variant": null
}
```

- `files[].preset`: `original` (360 px), `thumb` (180 px), and download sizes for `discord`, `telegram`, `whatsapp`, `slack`. `motion` (animated WebP) only when you ask for it — see below.
- Still pictures by default. To get the animated file in `files`, ask for it: `stickers.get(id, { motion: 'include' })` / `collection(id, { motion: 'include' })` (Android and iOS: `motion = "include"`), the server API `?motion=include`, the MCP tool `get_sticker` with `motion: "include"`. `motionAvailable` tells you whether there is one to ask for.
- Text falls back from the requested language to its base language, then English, then Korean. `lang` tells you which one you got.

## Languages

`ko en ja zh-Hans zh-Hant es pt-BR fr de id th vi`. Without `lang`, the device language is used (English when it is not one of these). Search finds stickers by words in the chosen language and in Korean.

## Caching

| | Web | React Native | Node | Android | iOS |
|---|---|---|---|---|---|
| Data | IndexedDB | AsyncStorage (when installed) | a folder in the OS temp dir (`cache.dir`) | app cache folder | Caches folder |
| Images | Cache Storage | the platform image cache | — (URLs only) | disk, 64 MB | disk, 64 MB |

- Reads answer from the cache first; updates are checked in the background.
- Nothing is fetched until stickers are first used. After that the SDK checks one tiny `version.json` (an ETag check, usually `304`) at most once a day (`refreshInterval`, plus up to 10% per device) — also when the app comes back after a day — and downloads only the files this device uses whose hash changed: one language-neutral list, the language file for the device (only on devices that search or open the picker), and the packs it has opened.
- Every downloaded file is checked against the hash in its name before it replaces the copy on the device; a failure, an outage, a full disk or no network keeps the last good copy. A failed check waits an hour (or `Retry-After`) before trying again.
- Image addresses are not in the data: the SDK builds them from short codes.
- Image URLs contain a content hash and are never re-checked.
- Withdrawn stickers are removed from the cache, from search and from the recent tab; a component showing one leaves an empty box.
- Pass your own store with `cache: { storage: { get, set, delete } }`, or `cache: false` for memory only.

## Motions (variants)

Animations are opt-in everywhere: components draw the still picture unless you set `animate`, and data calls return still files unless you pass `motion: 'include'`.

A sticker can have several animations. Each has an `id` that never changes, a `creatorId`, and files `motion` (loops), `once` (plays once and stops), `poster`.

| Prop / attribute | Values | Default |
|---|---|---|
| `animate` | `off` · `best` · `random` · a variant id | `off` (still picture) |
| `by` | a creator id — choose only among that creator's motions | |
| `trigger` | `visible` · `hover` · `press` | `visible` |
| `repeat` | `loop` · `1` | `loop` |

In a chat, decide the motion once when sending and store it with the message, so everyone sees the same one:

```js
import { resolveVariant } from '@kwayri/stickers';

const variantId = await resolveVariant(stickerId, { animate: 'random', previousVariantId: lastSent });
send({ stickerId, variantId });          // later: <KwayriSticker id={stickerId} animate={variantId ?? 'off'} />
```

`<KwayriVariantPicker id onSelect>` shows the still picture and every motion; `onSelect` receives `{ stickerId, variantId }` (`null` = still).
When a motion is removed or no longer matches, the still picture is drawn.
Credit for a motion: `AI sticker by Kwayri · Animation by @handle` (`withVariant(asset, variant).attribution`).

## API keys

`createKwayri({ key })` identifies your app on usage signals; the catalog is the same daily-checked delivery and search runs on the device, with or without a key — your users never wait on our API. The server API (`https://api.kwayri.ai/v1/stickers`, header `X-Kwayri-Key`, `kw_sk_…` on servers) is for server-side integrations — still pictures by default, `?motion=include` on `/search`, `/packs/:slug` and `/items/:id` for the animated file; its picture fields are short codes, which this SDK turns into addresses on Node.

## Usage signals

Off by default. Opt in with `createKwayri({ telemetry: true })`, `createKwayri({ telemetry: { enabled: true, project, endpoint } })`, `<script src="…/kwayri.js" data-telemetry="on">`, or `<kwayri-sticker data-telemetry="on">`. When enabled, anonymous sticker selections and usage help determine Kwayri Stickers popularity rankings and the default recommended animation (`best`). Call `client.signal('copy' | 'save', { stickerId, variantId })` for custom copy/save buttons, and `client.telemetry?.setEnabled(false)` or `client.close()` to stop and discard queued signals immediately.
