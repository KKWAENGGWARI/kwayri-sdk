// "Which motion?" row under one sticker (docs/ASSET.md §6.3). Used by <KwayriVariantPicker> (web) and <kwayri-variant-picker>.
import { pickFile } from '../asset.js';
import { pickerText, variantLabel } from '../picker-text.js';
import { installStyles } from './picker.js';

const CSS = `
.kw-variants{contain:inline-size;display:flex;gap:8px;overflow-x:auto;scrollbar-width:none;padding:4px;--kw-accent:#3d4df5;--kw-cell:#f4f5f8}
.kw-variants::-webkit-scrollbar{display:none}
.kw-variant{position:relative;flex:none;width:var(--kw-variant-size,64px);height:var(--kw-variant-size,64px);padding:4px;border:0;border-radius:14px;background:var(--kw-cell);cursor:pointer;box-shadow:inset 0 0 0 2px transparent;transition:box-shadow .18s,transform .15s}
.kw-variant:active{transform:scale(.94)}
.kw-variant[aria-pressed=true]{box-shadow:inset 0 0 0 2px var(--kw-accent)}
.kw-variant img{width:100%;height:100%;object-fit:contain;display:block}
.kw-variant[aria-pressed=true]::after{content:'';position:absolute;top:4px;right:4px;width:16px;height:16px;border-radius:50%;background:var(--kw-accent) url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 16 16'%3E%3Cpath d='m4.5 8.2 2.3 2.3 4.7-4.9' fill='none' stroke='white' stroke-width='2' stroke-linecap='round' stroke-linejoin='round'/%3E%3C/svg%3E") center/16px no-repeat}
.kw-variant:focus-visible{outline:2px solid var(--kw-accent);outline-offset:2px}
`;

/** options: { client, id, by?, value? (variantId | null), onSelect({ stickerId, variantId }), lang? } */
export function mountVariantPicker(root, options) {
  let opts = { ...options };
  const doc = root.ownerDocument || root;
  installStyles(root, 'variants', CSS);
  const row = doc.createElement('div');
  row.className = 'kw-variants';
  row.setAttribute('role', 'group');
  root.append(row);
  let ticket = 0;
  let selected = opts.value;
  let cells = [];
  let loadedId = null;
  let subClient = null;
  let stop = null;

  const clearCells = () => {
    cells = [];
    loadedId = null;
    row.replaceChildren();
  };

  const cell = (label, url, stickerId, variantId, packId, client) => {
    const button = doc.createElement('button');
    button.type = 'button';
    button.className = 'kw-variant';
    button.title = label;
    button.setAttribute('aria-label', label);
    button.dataset.variant = variantId ?? '';
    const img = doc.createElement('img');
    img.alt = '';
    img.draggable = false;
    client.image(url).then((src) => { img.src = src; });
    button.append(img);
    button.addEventListener('click', () => {
      selected = variantId;
      mark();
      client.signal?.(variantId ? 'variant_pick' : 'pick', { stickerId, packId, variantId: variantId ?? 0 });
      opts.onSelect?.({ stickerId, variantId });
    });
    return button;
  };
  const mark = () => cells.forEach((b) => b.setAttribute('aria-pressed', String((b.dataset.variant || null) === (selected ?? null))));

  async function load() {
    const mine = ++ticket;
    const { client, id, by } = opts;
    if (!id) return clearCells();
    if (loadedId && loadedId !== id) clearCells();
    const t = pickerText(opts.lang || client.lang);
    const [asset, variants] = await Promise.all([client.draw(id).catch(() => null), client.stickers.variants(id, { by }).catch(() => [])]);
    if (mine !== ticket) return;
    if (!asset) return clearCells();
    const still = pickFile(asset, { size: 64, scale: 2, animate: false });
    const packId = asset.collection?.id;
    loadedId = asset.id;
    cells = [
      ...(still ? [cell(t('still'), still.url, asset.id, null, packId, client)] : []),
      ...variants.map((v) => cell(variantLabel(v, t), v.files.motion.url, asset.id, v.id, packId, client)),
    ];
    row.replaceChildren(...cells);
    mark();
  }

  function bind() {
    if (subClient === opts.client) return;
    stop?.();
    subClient = opts.client;
    stop = subClient.subscribe((event) => { if (event.type === 'update') load(); });
  }

  bind();
  load();

  return {
    update(next) {
      const reload = ['client', 'id', 'by', 'lang'].some((k) => k in next && next[k] !== opts[k]);
      opts = { ...opts, ...next };
      if ('value' in next) selected = next.value;
      bind();
      if (reload) load();
      else mark();
    },
    destroy() {
      ticket += 1;
      stop?.();
      stop = null;
      subClient = null;
      row.remove();
    },
  };
}
