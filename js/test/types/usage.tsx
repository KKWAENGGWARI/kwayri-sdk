// Compiles against the published types (npm run types).
import { createKwayri, decodeMedia, mediaUrl, resolveVariant, withVariant, type Asset, type Variant } from '@kwayri/stickers';
import { KwayriPicker, KwayriProvider, KwayriSticker, KwayriVariantPicker, useStickerSearch } from '@kwayri/stickers/react';
import '@kwayri/stickers/element';

const kwayri = createKwayri({ lang: 'en', cache: false, telemetry: false });
const optedIn = createKwayri({ lang: 'en', cache: false, telemetry: { enabled: true, project: 'example-web', endpoint: 'https://stickers.kwayri.ai' } });
export async function demo(): Promise<string | null> {
  const asset: Asset = await kwayri.stickers.get('aengkol-01-01');
  const moving: Asset = await kwayri.stickers.get('bongkkori-01-02', { motion: 'include' });
  const hint: boolean = moving.animated || asset.motionAvailable;
  void hint;
  const variants: Variant[] = await kwayri.stickers.variants(asset.id, { by: 'u_alice' });
  const sheetJson: string | null = variants[0]?.files.sheet?.json ?? null;
  void sheetJson;
  decodeMedia('AcWSpfZD', 'bongkkori-01-02');
  mediaUrl('AcWSpfZD', 'bongkkori-01-02', 'https://stickers.kwayri.ai');
  const credited = withVariant(asset, variants[0] ?? null);
  credited.attribution.text.toUpperCase();
  optedIn.signal('copy', { stickerId: asset.id, packId: asset.collection.id, variantId: 0 });
  optedIn.signal('save', { stickerId: asset.id, variantId: variants[0]?.id ?? 0 });
  await optedIn.telemetry?.flush();
  optedIn.telemetry?.setEnabled(false);
  optedIn.close();
  return resolveVariant(asset.id, { animate: 'random', previousVariantId: null });
}

export function App() {
  const { results } = useStickerSearch('hi', { limit: 4 });
  return (
    <KwayriProvider lang="en" telemetry={{ enabled: true, project: 'example-web' }}>
      <KwayriSticker id="aengkol-01-01" animate="best" trigger="press" repeat={1} by="u_alice" />
      <KwayriPicker onSelect={(a) => a.files[0].url} theme="auto" />
      <KwayriVariantPicker id="aengkol-01-01" onSelect={({ variantId }) => variantId} />
      {results.map((a) => <KwayriSticker key={a.id} asset={a} size={48} />)}
    </KwayriProvider>
  );
}

document.addEventListener('kwayri-select', (e) => e.detail);
