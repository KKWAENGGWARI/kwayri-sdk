// iOS test expectations from the JS reference (docs/ASSET.md §2, CACHE.md §6): toAsset A/B and emotion filters
// over the shared fixtures `js/test/fixtures/data`. Run: node ios/Tests/fixtures/make-js-expected.mjs
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const sdk = path.resolve(here, '../../..');
const { toAsset } = await import(pathToFileURL(path.join(sdk, 'js/src/asset.js')).href);
const { rank, wordsIn } = await import(pathToFileURL(path.join(sdk, 'js/src/search.js')).href);
const { languageChain } = await import(pathToFileURL(path.join(sdk, 'js/src/lang.js')).href);
const { withVariant } = await import(pathToFileURL(path.join(sdk, 'js/src/variants.js')).href);

const dir = path.join(sdk, 'js/test/fixtures/data');
const read = (rel) => JSON.parse(fs.readFileSync(path.join(dir, rel), 'utf8'));
const root = read('version.json');
const base = read(`b.${root.base}.json`);
const lang = (code) => read(`l/${code}.${root.langs[code]}.json`);
const packRow = (slug) => base.packs.find((p) => p.slug === slug);
const slugOf = (id) => id.replace(/-\d+$/, '');
const origin = 'https://stickers.test';
const site = 'https://stickers.kwayri.ai';

const assets = {};
for (const [id, code] of [['aengkol-01-01', 'en'], ['bongkkori-01-02', 'ja'], ['jureunat-01-06', 'ko'], ['aengkol-01-05', 'th']]) {
  const row = packRow(slugOf(id));
  const detail = read(`p/${row.slug}.${row.detail}.json`);
  assets[`A|${id}|${code}`] = toAsset(detail.stickers.find((s) => s.id === id), { origin, site, lang: lang(code), chain: languageChain(code, Object.keys(root.langs)), pack: row, detail });
}
for (const [id, code] of [['bongkkori-01-02', 'en'], ['jureunat-01-01', 'ko']]) {
  assets[`B|${id}|${code}`] = toAsset(base.stickers.find((s) => s.id === id), { origin, site, lang: lang(code), pack: packRow(slugOf(id)) });
}

// D: draw() — pack detail only, no language file; titles from the detail's `label` along the chain.
for (const [id, code] of [['aengkol-01-01', 'ja'], ['bongkkori-01-02', 'pt-BR'], ['jureunat-01-06', 'ko'], ['aengkol-01-05', 'ar']]) {
  const row = packRow(slugOf(id));
  const detail = read(`p/${row.slug}.${row.detail}.json`);
  const chain = languageChain(code, Object.keys(root.langs));
  assets[`D|${id}|${code}`] = toAsset(detail.stickers.find((s) => s.id === id), { origin, site, lang: null, chain, pack: row, detail });
}

const emotions = {};
for (const code of ['en', 'ko', 'ja']) {
  const file = lang(code);
  emotions[code] = file.chips.map((chip) => ({
    id: chip.id,
    label: chip.label,
    ids: rank(base.stickers, chip.q || chip.label, (r) => wordsIn(file.stickers[r.id]), file.packs).map((r) => r.id),
  }));
}

const baseAsset = assets['A|bongkkori-01-02|ja'];
const variantAttributions = {
  none: withVariant(baseAsset, null, site).attribution,
  officialKwayri: withVariant(baseAsset, { id: 'k-bongkkori-01-02', stickerId: 'bongkkori-01-02', creatorId: 'kwayri', creator: { id: 'kwayri', handle: 'kwayri', name: 'Kwayri' } }, site).attribution,
  officialFlag: withVariant(baseAsset, { id: 'v_staff', stickerId: 'bongkkori-01-02', creatorId: 'staff_1', creator: { id: 'staff_1', handle: 'staff', name: 'Staff', official: true } }, site).attribution,
  contributorHandle: withVariant(baseAsset, { id: 'v_alice_wave', stickerId: 'bongkkori-01-02', creatorId: 'u_alice', creator: { id: 'u_alice', handle: 'alice', name: 'Alice' } }, site).attribution,
  contributorAnonymous: withVariant(baseAsset, { id: 'v_anon', stickerId: 'bongkkori-01-02', creatorId: 'cr_9f8a12', creator: { id: 'cr_9f8a12', handle: null, name: null } }, site).attribution,
};

fs.writeFileSync(path.join(here, 'js-expected.json'), `${JSON.stringify({ origin, site, assets, emotions, variantAttributions }, null, 1)}\n`);
console.log('wrote', path.join(here, 'js-expected.json'));
