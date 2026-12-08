# Examples

| Folder | What it shows | Run |
|---|---|---|
| `html` | One script tag: a picker, and a sent sticker that plays its most popular motion | open `index.html` |
| `node` | Search from a script | `npm install && node search.mjs "thank you" en` |
| `vite-react` | A small chat: picker → choose a motion → send | `npm install && npm run dev` |
| `next` | Search in a React Server Component; stickers are in the server HTML | `npm install && npm run dev` |
| `rn` | The same chat in React Native, cached across restarts with AsyncStorage | `npm install && npm run android` (or `ios` after `pod install`) |

Every example reads https://stickers.kwayri.ai by default. To point at a local dev server, set `KWAYRI_ORIGIN` (Node, Next), `VITE_KWAYRI_ORIGIN` (Vite) or `ORIGIN` in `rn/config.ts`.
