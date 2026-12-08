// The sticker picker as plain DOM. <KwayriPicker> (React web) and <kwayri-picker> both mount this.
import { clientForLang } from '../client-lang.js';
import { createPickerModel } from '../picker-model.js';
import { pickerText } from '../picker-text.js';
import { PICKER_CSS } from './styles.js';

const ICON_SEARCH = '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="11" cy="11" r="7"/><path d="m20 20-3.5-3.5"/></svg>';
const ICON_RECENT = '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/></svg>';

export function installStyles(target, id, css) {
  const doc = target.ownerDocument || target;
  const host = target.nodeType === 11 ? target : doc.head;
  if (host.querySelector(`style[data-kwayri="${id}"]`)) return;
  const style = doc.createElement('style');
  style.dataset.kwayri = id;
  style.textContent = css;
  host.append(style);
}

/**
 * root: an element or shadow root to render into.
 * options: { client, lang?, onSelect(asset), emotions = true, theme = 'light' | 'dark' | 'auto', height? }
 */
export function mountPicker(root, options) {
  let opts = { emotions: true, theme: 'light', ...options };
  const doc = root.ownerDocument || root;
  const view = doc.defaultView;
  installStyles(root, 'picker', PICKER_CSS);
  const el = (tag, attrs = {}, children = []) => {
    const node = doc.createElement(tag);
    for (const [name, value] of Object.entries(attrs)) {
      if (value == null || value === false) continue;
      if (name.startsWith('on')) node.addEventListener(name.slice(2), value);
      else if (name === 'html') node.innerHTML = value;
      else node.setAttribute(name, value === true ? '' : value);
    }
    node.append(...[].concat(children).filter((c) => c != null));
    return node;
  };

  let client;
  let model;
  let t;
  let appliedLang = null;
  let stop;
  let drawn = {};

  const input = el('input', { type: 'search', enterkeyhint: 'search', autocomplete: 'off', oninput: () => { clear.hidden = !input.value; model.type(input.value); } });
  const clear = el('button', { type: 'button', class: 'kw-clear', hidden: true, onclick: () => { input.value = ''; clear.hidden = true; model.type(''); input.focus(); } });
  const form = el('form', { class: 'kw-search', role: 'search', onsubmit: (e) => { e.preventDefault(); input.blur(); } }, [el('span', { html: ICON_SEARCH }).firstChild, input, clear]);
  const chips = el('div', { class: 'kw-row kw-chips' });
  const tabs = el('div', { class: 'kw-row kw-tabs', role: 'tablist' });
  const body = el('div', { class: 'kw-body', 'aria-live': 'polite' });
  const credit = el('a', { class: 'kw-credit', href: 'https://kwayri.ai', target: '_blank', rel: 'noopener' }, 'AI sticker by Kwayri');
  const frame = el('div', { class: 'kw-picker' }, [form, chips, tabs, body, credit]);
  root.append(frame);

  const observe = (container, margin) => (view?.IntersectionObserver ? new view.IntersectionObserver((entries, obs) => {
    for (const entry of entries) if (entry.isIntersecting) { obs.unobserve(entry.target); show(entry.target); }
  }, { root: container, rootMargin: margin }) : null);
  const io = observe(body, '160px');
  const tabIo = observe(tabs, '0px 44px');

  function show(img) {
    const url = img.dataset.src;
    const owner = client;
    owner.image(url).then((src) => { if (client === owner && img.dataset.src === url) img.src = src; });
  }
  // Both grid tiles and pack tab covers load lazily as they intersect their scroll container.
  function image(url, observer = io) {
    const img = el('img', { alt: '', draggable: 'false', loading: 'lazy', 'data-src': url });
    const ready = client.peekImage(url);
    if (ready) img.src = ready;
    else if (observer) observer.observe(img);
    else show(img);
    return img;
  }

  const chip = (label, pressed, onclick) => el('button', { type: 'button', class: 'kw-chip', 'aria-pressed': pressed == null ? null : String(pressed), onclick }, label);

  function render(s) {
    if (opts.lang && clientForLang(opts.client, opts.lang) !== client) {
      connect();
      return;
    }
    const activeLang = opts.lang || client.lang;
    if (activeLang !== appliedLang) apply();
    if (s.emotions !== drawn.emotions || s.emotion !== drawn.emotion || t !== drawn.t) {
      chips.hidden = !opts.emotions || !s.emotions.length;
      chips.replaceChildren(chip(t('all'), !s.emotion, () => model.feel(null)), ...s.emotions.map((e) => chip(e.label, s.emotion === e.id, () => model.feel(s.emotion === e.id ? null : e.id))));
    }
    tabs.hidden = Boolean(s.query || s.emotion) || !s.collections.length;
    const hasRecent = s.recent.length > 0;
    const hadRecent = Boolean(drawn.recent?.length);
    if (s.collections !== drawn.collections || hasRecent !== hadRecent || t !== drawn.t) {
      tabIo?.disconnect();
      const tab = (id, label, content) => el('button', { type: 'button', class: 'kw-tab', role: 'tab', 'data-tab': id, title: label, 'aria-label': label, 'aria-selected': String(s.tab === id), onclick: () => model.open(id), ...content });
      tabs.replaceChildren(
        ...(hasRecent ? [tab('recent', t('recent'), { html: ICON_RECENT })] : []),
        ...s.collections.map((c) => { const b = tab(c.id, t('packLabel', { name: c.name }), {}); b.title = c.name; if (c.cover) b.append(image(c.cover, tabIo)); return b; }),
      );
    } else if (s.tab !== drawn.tab) {
      for (const b of tabs.children) b.setAttribute('aria-selected', String(b.dataset.tab === s.tab));
    }
    if (s.phase !== drawn.phase || s.items !== drawn.items || t !== drawn.t) {
      io?.disconnect();
      body.replaceChildren(content(s));
    }
    if (s.items !== drawn.items) body.scrollTop = 0;
    drawn = { ...s, t };
  }

  function content(s) {
    if (s.phase === 'loading') return el('div', { class: 'kw-grid', 'aria-label': t('loading') }, Array.from({ length: 12 }, () => el('span', { class: 'kw-tile is-wait' })));
    if (s.phase === 'error') {
      const code = String(s.error?.code || '');
      if (code.startsWith('APP_')) {
        const key = code === 'APP_SUSPENDED' ? 'appSuspended' : code === 'APP_ORIGIN_DENIED' ? 'appOriginDenied' : 'appRequired';
        return el('div', { class: 'kw-note', role: 'alert' }, [
          el('b', {}, t(key)),
          el('a', { href: 'https://platform.kwayri.ai/console', target: '_blank', rel: 'noopener' }, 'platform.kwayri.ai/console'),
          el('button', { type: 'button', class: 'kw-retry', onclick: () => model.retry() }, t('retry')),
        ]);
      }
      const offline = code === 'NETWORK' || view?.navigator?.onLine === false;
      return el('div', { class: 'kw-note', role: 'alert' }, [el('b', {}, t(offline ? 'offline' : 'loadError')), el('button', { type: 'button', class: 'kw-retry', onclick: () => model.retry() }, t('retry'))]);
    }
    if (s.phase === 'empty') {
      const label = s.query || s.emotions.find((e) => e.id === s.emotion)?.label || '';
      return el('div', { class: 'kw-note' }, [
        el('b', {}, t('noResults', { q: label })),
        s.emotions.length ? el('span', {}, t('noResultsHint')) : null,
        el('div', { class: 'kw-row' }, s.emotions.slice(0, 6).map((e) => chip(e.label, null, () => { input.value = ''; clear.hidden = true; model.suggest(e.id); }))),
      ]);
    }
    return el('div', { class: 'kw-grid' }, s.items.map((asset) => {
      const thumb = asset.files.find((f) => f.preset === 'thumb') || asset.files[0];
      return el('button', { type: 'button', class: 'kw-tile', title: asset.title, 'aria-label': t('stickerLabel', { title: asset.title }), onclick: () => model.choose(asset) }, thumb ? image(thumb.url) : null);
    }));
  }

  function connect() {
    stop?.();
    model?.destroy();
    client = clientForLang(opts.client, opts.lang);
    apply();
    model = createPickerModel(client, { emotions: opts.emotions, onSelect: (asset) => opts.onSelect?.(asset) });
    stop = model.subscribe(render);
    drawn = {};
    input.value = '';
    clear.hidden = true;
    model.start();
  }

  function apply() {
    appliedLang = opts.lang || (client || opts.client).lang;
    t = pickerText(appliedLang);
    frame.dataset.theme = opts.theme;
    const rawHeight = opts.height == null ? '' : String(opts.height).trim();
    frame.style.setProperty('--kw-height', /^\d+(?:\.\d+)?$/.test(rawHeight) ? `${rawHeight}px` : rawHeight);
    input.placeholder = t('searchPlaceholder');
    input.setAttribute('aria-label', t('searchLabel'));
    clear.textContent = t('clear');
  }

  connect();
  render(model.get());

  return {
    update(next) {
      const prevEmotions = opts.emotions;
      opts = { ...opts, ...next };
      const nextClient = clientForLang(opts.client, opts.lang);
      const restart = nextClient !== client || opts.emotions !== prevEmotions;
      if (restart) connect();
      else apply();
      render(model.get());
    },
    destroy() {
      stop?.();
      model.destroy();
      io?.disconnect();
      tabIo?.disconnect();
      frame.remove();
    },
  };
}
