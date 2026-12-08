// node search.mjs "thank you" [lang]
import { createKwayri } from '@kwayri/stickers';

const [query = 'thank you', lang = 'en'] = process.argv.slice(2);
const kwayri = createKwayri({ lang, origin: process.env.KWAYRI_ORIGIN, watch: false });

const results = await kwayri.stickers.search(query, { limit: 5 });
for (const sticker of results) {
  console.log(`${sticker.title.padEnd(24)} ${sticker.collection.name.padEnd(28)} ${sticker.files[0].url}`);
}
const motion = await kwayri.stickers.resolveVariant(results.find((s) => s.animated)?.id ?? results[0].id, { animate: 'best' });
console.log(`motion to send: ${motion ?? 'still'}`);
console.log(kwayri.attribution().text);
