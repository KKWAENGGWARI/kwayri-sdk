// Web components (definitions only — importing kwayri/element registers them): <kwayri-sticker>, <kwayri-asset> (with the credit line), <kwayri-picker>, <kwayri-variant-picker>.
import { ATTRIBUTION, chooseVariant, defaultKwayri, pickFile, playFile, withVariant } from '@kwayri/stickers';
import { clientWith } from '../client-lang.js';
import { mountPicker } from '../dom/picker.js';
import { mountVariantPicker } from '../dom/variant-picker.js';

function telemetryAttr(el) {
  const raw = el.getAttribute('data-telemetry');
  if (raw == null) return undefined;
  if (raw === 'on' || raw === 'true' || raw === '') {
    const project = el.getAttribute('data-telemetry-project') || undefined;
    const endpoint = el.getAttribute('data-telemetry-endpoint') || undefined;
    return project || endpoint ? { enabled: true, project, endpoint } : true;
  }
  if (raw === 'off' || raw === 'false') return false;
  return undefined;
}
function clientFor(el) {
  return clientWith(defaultKwayri(), {
    appId: el.getAttribute('app-id') || undefined,
    lang: el.getAttribute('lang') || undefined,
    origin: el.getAttribute('origin') || undefined,
    key: el.getAttribute('api-key') || undefined,
    telemetry: telemetryAttr(el),
  });
}

const HTMLElementBase = typeof HTMLElement === 'undefined' ? class {} : HTMLElement;
const warned = new Set();

/**
 * <kwayri-sticker sticker="id" size="96" animate="off|best|random|<variantId>" by="<creatorId>" trigger="visible|hover|press" repeat="loop|1">
 * `id` works in place of `sticker`. Events: kwayri-load, kwayri-error.
 */
class KwayriSticker extends HTMLElementBase {
  static observedAttributes = ['sticker', 'id', 'size', 'animate', 'by', 'trigger', 'repeat', 'app-id', 'lang', 'origin', 'api-key', 'alt', 'data-telemetry', 'data-telemetry-project', 'data-telemetry-endpoint'];

  constructor() {
    super();
    const root = this.attachShadow({ mode: 'open' });
    root.innerHTML = `<style>:host{display:inline-block;vertical-align:middle;line-height:0}img{display:block;object-fit:contain}
      img:focus-visible{outline:2px solid #3d4df5;outline-offset:2px;border-radius:8px}
      .credit{display:block;margin-top:4px;font:11px/1.4 system-ui,sans-serif;color:#6b7080}.credit a{color:inherit;text-decoration:none}</style>`;
    this.img = document.createElement('img');
    this.img.setAttribute('part', 'image');
    this.img.draggable = false;
    this.img.hidden = true;
    this.img.addEventListener('load', () => {
      this.loaded = true;
      this.syncRender();
      this.dispatchEvent(new CustomEvent('kwayri-load', { detail: this.asset }));
    });
    this.img.addEventListener('error', () => this.dispatchEvent(new CustomEvent('kwayri-error', { detail: { code: 'NETWORK' } })));
    this.img.addEventListener('pointerenter', (e) => { if (this.trigger() === 'hover' && e.pointerType === 'mouse') this.start(); });
    this.img.addEventListener('pointerleave', (e) => { if (this.trigger() === 'hover' && e.pointerType === 'mouse') this.stop(); });
    this.img.addEventListener('click', () => { if (this.variant && this.trigger() !== 'visible') this.toggle(); });
    this.img.addEventListener('keydown', (e) => {
      if (this.variant && this.trigger() !== 'visible' && (e.key === 'Enter' || e.key === ' ')) {
        e.preventDefault();
        this.toggle();
      }
    });
    root.append(this.img);
    this.visible = true;
    this.halfVisible = false;
    this.loaded = false;
    this.renderTimer = null;
    this.renderedKey = null;
    this.pickedSticker = null;
    this.pickedVariant = null;
    this.subClient = null;
    this.onVis = () => {
      if (document.visibilityState === 'hidden') this.clearRenderTimer();
      else this.syncRender();
    };
    this.run = 0;
    this.playing = false;
  }

  connectedCallback() {
    if (typeof IntersectionObserver === 'function') {
      this.io = new IntersectionObserver((entries) => {
        const entry = entries[entries.length - 1];
        this.visible = Boolean(entry?.isIntersecting);
        this.halfVisible = Boolean(entry && entry.isIntersecting && entry.intersectionRatio >= 0.5);
        if (this.variant && this.trigger() === 'visible') {
          if (this.visible) { if (!(this.once() && this.played)) this.start(); } else this.stop();
        }
        this.syncRender();
      }, { threshold: [0, 0.5] });
      this.io.observe(this);
    } else {
      this.visible = true;
      this.halfVisible = true;
    }
    document.addEventListener('visibilitychange', this.onVis);
    this.syncSub();
    this.load();
  }

  disconnectedCallback() {
    this.ticket = null;
    this.io?.disconnect();
    this.io = null;
    this.unsubscribe?.();
    this.unsubscribe = null;
    this.subClient = null;
    document.removeEventListener('visibilitychange', this.onVis);
    clearTimeout(this.timer);
    this.clearRenderTimer();
    this.clearImage();
  }

  syncSub() {
    const next = this.client();
    if (next === this.subClient) return;
    this.unsubscribe?.();
    this.subClient = next;
    this.unsubscribe = next.subscribe((event) => { if (event.type === 'update') this.load(); });
  }

  clearImage() {
    this.shown = null;
    if (this.made) {
      URL.revokeObjectURL(this.made);
      this.made = null;
    }
    this.img.hidden = true;
    this.img.removeAttribute('src');
  }

  syncInteractive() {
    const on = Boolean(this.variant) && this.trigger() !== 'visible';
    this.img.style.cursor = on ? 'pointer' : '';
    if (on) {
      this.img.tabIndex = 0;
      this.img.setAttribute('role', 'button');
      this.img.setAttribute('aria-pressed', String(this.playing));
    } else {
      this.img.removeAttribute('tabindex');
      this.img.removeAttribute('role');
      this.img.removeAttribute('aria-pressed');
    }
  }

  clearRenderTimer() {
    if (this.renderTimer) {
      clearTimeout(this.renderTimer);
      this.renderTimer = null;
    }
  }

  syncRender() {
    const asset = this.asset;
    const client = this.client();
    const variantId = this.variant?.id ?? 0;
    const key = asset ? `${asset.id}|${variantId}` : null;
    if (!this.loaded || !this.halfVisible || !key || !client.telemetry || document.visibilityState === 'hidden' || this.renderedKey === key) {
      this.clearRenderTimer();
      return;
    }
    if (this.renderTimer) return;
    this.renderTimer = setTimeout(() => {
      this.renderTimer = null;
      if (!this.isConnected || !this.loaded || !this.halfVisible || document.visibilityState === 'hidden') return;
      if (!this.asset || `${this.asset.id}|${this.variant?.id ?? 0}` !== key) return;
      this.renderedKey = key;
      client.signal?.('render', { stickerId: this.asset.id, packId: this.asset.collection?.id, variantId });
    }, 1000);
  }

  attributeChangedCallback() {
    if (this.isConnected) {
      this.syncSub();
      this.load();
    }
  }

  client() { return clientFor(this); }
  size() { return Number(this.getAttribute('size')) || 96; }
  trigger() { return this.getAttribute('trigger') || 'visible'; }
  once() { return this.getAttribute('repeat') === '1'; }

  start() {
    if (!this.variant) return;
    clearTimeout(this.timer);
    this.played = true;
    this.run += 1;
    this.playing = true;
    if (this.once() && !this.variant.files.once && this.variant.durationMs) this.timer = setTimeout(() => { this.playing = false; this.syncInteractive(); this.paint(); }, this.variant.durationMs);
    this.syncInteractive();
    this.paint();
  }

  stop() {
    if (this.once()) return;
    clearTimeout(this.timer);
    this.playing = false;
    this.syncInteractive();
    this.paint();
  }

  toggle() {
    if (this.playing && !this.once()) this.stop();
    else this.start();
  }

  async load() {
    // `sticker` avoids duplicate HTML ids when one sticker appears twice; `id` also works.
    const id = this.getAttribute('sticker') || this.getAttribute('id');
    const ticket = (this.ticket = {});
    const size = `${this.size()}px`;
    // <kwayri-asset> keeps its credit line on one row under the picture.
    if (!this.shadowRoot.querySelector('.credit')) this.style.width = size;
    this.img.style.width = size;
    this.img.style.height = size;
    clearTimeout(this.timer);
    this.clearRenderTimer();
    this.loaded = false;
    this.renderedKey = null;
    this.variant = null;
    this.playing = false;
    this.played = false;
    if (!id) {
      this.asset = null;
      this.pickedSticker = null;
      this.pickedVariant = null;
      delete this.dataset.variant;
      this.clearImage();
      this.updateCredit?.();
      this.syncInteractive();
      return;
    }
    if (this.asset && this.asset.id !== id) {
      this.asset = null;
      this.clearImage();
    }
    const client = this.client();
    const animate = this.getAttribute('animate') || 'off';
    const by = this.getAttribute('by') || undefined;
    try {
      // Fetch pack detail and variants in parallel so animate="best" paints once instead of still then motion (R56).
      const [asset, variants] = await Promise.all([
        client.draw(id),
        animate === 'off' ? [] : client.stickers.variants(id, { by }).catch(() => []),
      ]);
      if (ticket !== this.ticket) return;
      this.asset = asset;
      const keep = animate === 'random' && this.pickedSticker === id && variants.some((v) => v.id === this.pickedVariant);
      const chosen = keep ? this.pickedVariant : chooseVariant(variants, { animate });
      if (animate === 'random') {
        this.pickedSticker = id;
        this.pickedVariant = chosen;
      } else {
        this.pickedSticker = null;
        this.pickedVariant = null;
      }
      this.variant = variants.find((v) => v.id === chosen) || null;
      if (this.variant) this.dataset.variant = this.variant.id;
      else delete this.dataset.variant;
      this.updateCredit?.();
      this.syncInteractive();
      if (this.variant && this.trigger() === 'visible' && this.visible) this.start();
      else this.paint();
    } catch (error) {
      if (ticket !== this.ticket) return;
      this.asset = null;
      delete this.dataset.variant;
      this.clearImage();
      this.updateCredit?.();
      this.syncInteractive();
      if (error.code === 'WITHDRAWN' && !warned.has(id)) {
        warned.add(id);
        console.warn(`[kwayri] sticker ${id} is no longer available`);
      }
      this.dispatchEvent(new CustomEvent('kwayri-error', { detail: { code: error.code || 'NETWORK', message: error.message } }));
    }
  }

  paint() {
    const asset = this.asset;
    if (!asset) return;
    const moving = this.playing ? playFile(this.variant, { repeat: this.getAttribute('repeat') || 'loop' }) : null;
    const file = moving || this.variant?.files.poster || pickFile(asset, { size: this.size(), scale: window.devicePixelRatio || 1, animate: false });
    if (!file) return;
    this.img.alt = this.getAttribute('alt') ?? asset.title;
    const fresh = Boolean(moving) && this.run > 1;
    const key = `${file.url}#${moving ? this.run : 0}`;
    if (this.shown === key) {
      this.syncRender();
      return;
    }
    this.shown = key;
    const show = (src) => {
      if (!this.isConnected || this.shown !== key) {
        if (fresh && src?.startsWith('blob:')) URL.revokeObjectURL(src);
        return;
      }
      if (this.made) URL.revokeObjectURL(this.made);
      this.made = fresh && src.startsWith('blob:') ? src : null;
      this.loaded = false;
      this.clearRenderTimer();
      this.img.src = src;
      this.img.hidden = false;
      if (this.img.complete && this.img.naturalWidth > 0) {
        this.loaded = true;
        this.syncRender();
      }
    };
    const ready = !fresh && this.client().peekImage(file.url);
    if (ready) show(ready);
    else this.client().image(file.url, { fresh }).then(show);
  }
}

class KwayriAsset extends KwayriSticker {
  constructor() {
    super();
    this.credit = document.createElement('span');
    this.credit.className = 'credit';
    this.credit.setAttribute('part', 'credit');
    this.shadowRoot.append(this.credit);
    this.updateCredit();
  }

  updateCredit() {
    if (!this.credit) return;
    let site;
    if (this.asset?.links?.page) {
      try { site = new URL(this.asset.links.page).origin; } catch { /* default site */ }
    }
    const credited = withVariant(this.asset || { attribution: ATTRIBUTION }, this.variant || null, site);
    this.credit.innerHTML = credited.attribution.html;
    for (const a of this.credit.querySelectorAll('a')) {
      a.target = '_blank';
      a.rel = 'noopener';
    }
  }
}

/** <kwayri-picker lang theme="light|dark|auto" height emotions="false"> — fires kwayri-select with the Asset. */
class KwayriPicker extends HTMLElementBase {
  static observedAttributes = ['app-id', 'lang', 'theme', 'height', 'emotions', 'origin', 'api-key', 'data-telemetry', 'data-telemetry-project', 'data-telemetry-endpoint'];

  constructor() {
    super();
    this.attachShadow({ mode: 'open' }).innerHTML = '<style>:host{display:block}</style>';
  }

  options() {
    return {
      client: clientFor(this),
      lang: this.getAttribute('lang') || undefined,
      theme: this.getAttribute('theme') || 'light',
      height: this.getAttribute('height') || undefined,
      emotions: this.getAttribute('emotions') !== 'false',
    };
  }

  connectedCallback() {
    this.picker ||= mountPicker(this.shadowRoot, {
      ...this.options(),
      onSelect: (asset) => this.dispatchEvent(new CustomEvent('kwayri-select', { detail: asset, bubbles: true, composed: true })),
    });
  }

  disconnectedCallback() {
    this.picker?.destroy();
    this.picker = null;
  }

  attributeChangedCallback() {
    this.picker?.update(this.options());
  }
}

/** <kwayri-variant-picker sticker="id" by value> — fires kwayri-select with { stickerId, variantId } (variantId null = still). */
class KwayriVariantPicker extends HTMLElementBase {
  static observedAttributes = ['sticker', 'id', 'by', 'value', 'app-id', 'lang', 'origin', 'api-key', 'data-telemetry', 'data-telemetry-project', 'data-telemetry-endpoint'];

  constructor() {
    super();
    this.attachShadow({ mode: 'open' }).innerHTML = '<style>:host{display:block}</style>';
  }

  options() {
    return {
      client: clientFor(this),
      id: this.getAttribute('sticker') || this.getAttribute('id'),
      by: this.getAttribute('by') || undefined,
      value: this.hasAttribute('value') ? this.getAttribute('value') || null : undefined,
      lang: this.getAttribute('lang') || undefined,
    };
  }

  connectedCallback() {
    this.picker ||= mountVariantPicker(this.shadowRoot, {
      ...this.options(),
      onSelect: (detail) => this.dispatchEvent(new CustomEvent('kwayri-select', { detail, bubbles: true, composed: true })),
    });
  }

  disconnectedCallback() {
    this.picker?.destroy();
    this.picker = null;
  }

  attributeChangedCallback() {
    if (!this.picker) return;
    const { value, ...rest } = this.options();
    this.picker.update(value === undefined ? rest : { ...rest, value });
  }
}

export function defineElements(registry = typeof customElements === 'undefined' ? null : customElements) {
  if (!registry) return;
  if (!registry.get('kwayri-sticker')) registry.define('kwayri-sticker', KwayriSticker);
  if (!registry.get('kwayri-asset')) registry.define('kwayri-asset', KwayriAsset);
  if (!registry.get('kwayri-picker')) registry.define('kwayri-picker', KwayriPicker);
  if (!registry.get('kwayri-variant-picker')) registry.define('kwayri-variant-picker', KwayriVariantPicker);
}
