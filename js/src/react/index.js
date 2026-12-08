import { createElement as h, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { pickFile } from '@kwayri/stickers';
import { clientForLang } from '../client-lang.js';
import { usePlayback, useKwayri, useSticker, useVariant, useVersion, warned } from './hooks.js';

export { KwayriProvider, useKwayri, useSticker, useStickerSearch, useVariant } from './hooks.js';

function useVisible(node, enabled) {
  const [visible, setVisible] = useState(true);
  useEffect(() => {
    if (!enabled || !node || typeof IntersectionObserver === 'undefined') return undefined;
    const io = new IntersectionObserver(([entry]) => setVisible(entry.isIntersecting));
    io.observe(node);
    return () => io.disconnect();
  }, [node, enabled]);
  return visible;
}

/**
 * Draws one sticker. Pass `id`, or an `asset` you already have (renders on the server too).
 * animate: 'off' (default) | 'best' | 'random' | a variantId · by: creatorId · trigger: 'visible' | 'hover' | 'press' · repeat: 'loop' | 1
 */
export function KwayriSticker({ id, asset: given, size = 96, alt, animate = 'off', by, trigger = 'visible', repeat = 'loop', className, style, onLoad, onError }) {
  const client = useKwayri();
  const { asset: loaded, status, error } = useSticker(given ? null : id);
  const asset = given || loaded;
  const variant = useVariant(asset?.id || id, animate === true ? 'best' : animate, by);
  const [node, setNode] = useState(null);
  const ref = useCallback((el) => setNode(el), []);
  const visible = useVisible(node, Boolean(variant) && trigger === 'visible');
  const playback = usePlayback(variant, { trigger, repeat, visible });
  // Screen density is read on mount so SSR HTML matches first client render;
  // waiting for mount before client.image() prevents Retina from downloading thumb then original.
  const [scale, setScale] = useState(null);
  useEffect(() => { setScale(typeof window !== 'undefined' ? window.devicePixelRatio || 1 : 1); }, []);
  const still1x = asset ? pickFile(asset, { size, scale: 1, animate: false }) : null;
  const still2x = asset ? pickFile(asset, { size, scale: 2, animate: false }) : null;
  const still = asset ? pickFile(asset, { size, scale: scale ?? 1, animate: false }) : null;
  const file = playback.file || variant?.files.poster || still;
  const url = file?.url;
  const stickerId = asset?.id ?? null;
  const packId = asset?.collection?.id;
  const variantId = variant?.id ?? 0;
  const fresh = Boolean(playback.file) && playback.run > 1;
  const imageKey = url ? `${stickerId}|${url}#${fresh ? playback.run : 0}` : '';
  const peek = url && !fresh ? client.peekImage(url) : null;
  const [resolved, setResolved] = useState(() => (url ? { stickerId, url, key: imageKey, src: peek || (given ? url : null) } : { stickerId: null, url: null, key: '', src: null }));
  const sameUrl = resolved.stickerId === stickerId && resolved.url === url && Boolean(stickerId);
  const src = !url || !asset ? null
    : peek || (resolved.key === imageKey ? resolved.src
      : sameUrl && fresh && resolved.src ? resolved.src
        : given && !fresh && scale == null ? url : null);
  const [loadedKey, setLoadedKey] = useState(null);
  const imgLoaded = Boolean(src && stickerId && loadedKey === `${stickerId}|${variantId}|${src}`);
  useEffect(() => {
    if (!src || !stickerId) return;
    if (node?.tagName === 'IMG' && node.complete && node.naturalWidth > 0) {
      setLoadedKey(`${stickerId}|${variantId}|${src}`);
    }
  }, [node, src, stickerId, variantId]);
  useEffect(() => {
    if (!url || !stickerId) {
      setResolved({ stickerId: null, url: null, key: '', src: null });
      return undefined;
    }
    if (scale == null) return undefined;
    let live = true;
    let made = null;
    const ready = !fresh && client.peekImage(url);
    if (ready) {
      setResolved({ stickerId, url, key: imageKey, src: ready });
    } else {
      setResolved((prev) => (prev.stickerId === stickerId && prev.url === url && fresh ? prev : { stickerId: null, url: null, key: '', src: null }));
      // A restart needs a new image address, or the browser keeps the finished animation.
      client.image(url, { fresh }).then(
        (next) => {
          if (live) {
            made = fresh ? next : null;
            setResolved({ stickerId, url, key: imageKey, src: next });
          } else if (fresh && next?.startsWith('blob:')) {
            URL.revokeObjectURL(next);
          }
        },
        () => {
          if (live) setResolved({ stickerId: null, url: null, key: '', src: null });
        },
      );
    }
    return () => {
      live = false;
      if (made?.startsWith('blob:')) setTimeout(() => URL.revokeObjectURL(made), 1000);
    };
  }, [client, stickerId, url, imageKey, fresh, scale]);
  useEffect(() => {
    if (status === 'withdrawn' && !warned.has(id)) {
      warned.add(id);
      console.warn(`[kwayri] sticker ${id} is no longer available`);
    }
    if ((status === 'withdrawn' || status === 'error') && error) onError?.(error);
  }, [status, error, id]);
  useEffect(() => {
    if (!client.telemetry || !imgLoaded || !stickerId || !node || typeof IntersectionObserver !== 'function') return undefined;
    let hold = null;
    let half = false;
    let done = false;
    const cancel = () => { if (hold) { clearTimeout(hold); hold = null; } };
    const start = () => {
      if (hold || done || (typeof document !== 'undefined' && document.visibilityState === 'hidden')) return;
      hold = setTimeout(() => {
        hold = null;
        if (done || (typeof document !== 'undefined' && document.visibilityState === 'hidden')) return;
        done = true;
        client.signal?.('render', { stickerId, packId, variantId });
        io.disconnect();
      }, 1000);
    };
    const onVis = () => { if (document.visibilityState === 'hidden') cancel(); else if (half) start(); };
    const io = new IntersectionObserver((entries) => {
      if (done) return;
      const entry = entries[entries.length - 1];
      half = Boolean(entry && entry.isIntersecting && entry.intersectionRatio >= 0.5);
      if (half) start(); else cancel();
    }, { threshold: [0, 0.5] });
    io.observe(node);
    if (typeof document !== 'undefined') document.addEventListener('visibilitychange', onVis);
    return () => {
      cancel();
      io.disconnect();
      if (typeof document !== 'undefined') document.removeEventListener('visibilitychange', onVis);
    };
  }, [client, node, imgLoaded, stickerId, packId, variantId]);
  const box = { width: size, height: size, ...style };
  if (!src || !asset) return h('span', { ref, className, style: { display: 'inline-block', ...box }, 'data-kwayri-state': status });
  const interactive = Boolean(variant) && trigger !== 'visible';
  const onKeyDown = (e) => {
    if (e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      playback.toggle();
    }
  };
  const events = !interactive ? {}
    : trigger === 'hover' ? {
        onPointerEnter: (e) => { if (e.pointerType === 'mouse') playback.start(); },
        onPointerLeave: (e) => { if (e.pointerType === 'mouse') playback.stop(); },
        onClick: playback.toggle,
        onKeyDown,
      }
    : { onClick: playback.toggle, onKeyDown };
  const ssrSrcSet = given && scale == null && !playback.file && !variant?.files.poster && still1x && still2x && still2x.url !== still1x.url
    ? `${still1x.url} 1x, ${still2x.url} 2x`
    : undefined;
  return h('img', {
    ref,
    className,
    src,
    srcSet: ssrSrcSet,
    alt: alt ?? asset.title,
    width: size,
    height: size,
    draggable: false,
    style: { objectFit: 'contain', cursor: interactive ? 'pointer' : undefined, ...box },
    'data-kwayri-variant': variant?.id,
    ...(interactive ? { tabIndex: 0, role: 'button', 'aria-pressed': playback.playing } : {}),
    onLoad: () => { setLoadedKey(`${stickerId}|${variantId}|${src}`); onLoad?.(asset); },
    onError: () => onError?.(Object.assign(new Error('Image failed to load'), { code: 'NETWORK' })),
    ...events,
  });
}

// The pickers' DOM code is a separate chunk: pages that only draw stickers never load it.
const loadDom = () => import('../dom/index.js');

function useMounted(name, props) {
  const baseClient = useKwayri();
  const baseVersion = useVersion(baseClient);
  const client = useMemo(() => clientForLang(baseClient, props.lang), [baseClient, props.lang, baseClient.lang, baseVersion]);
  const ref = useRef(null);
  const instance = useRef(null);
  const latest = useRef({ props, client });
  latest.current = { props, client };
  useEffect(() => {
    let live = true;
    loadDom().then(
      (dom) => {
        if (!live || !ref.current) return;
        const { onSelect, onError, className, style, ...rest } = latest.current.props;
        instance.current = dom[name](ref.current, {
          ...rest,
          client: latest.current.client,
          onSelect: (value) => latest.current.props.onSelect?.(value),
        });
      },
      (error) => {
        if (live) latest.current.props.onError?.(error);
      },
    );
    return () => { live = false; instance.current?.destroy(); instance.current = null; };
  }, []);
  const { onSelect, onError, className, style, ...rest } = props;
  useEffect(() => { instance.current?.update({ client, ...rest }); }, [client, ...Object.values(rest)]);
  return h('div', { ref, className, style });
}

/** A sticker picker. `onSelect` receives the chosen Asset. */
export function KwayriPicker({ onSelect, onError, lang, emotions = true, theme = 'light', height, className, style }) {
  return useMounted('mountPicker', { onSelect, onError, lang, emotions, theme, height, className, style });
}

/** A row to choose a sticker's motion. `onSelect({ stickerId, variantId })`; the still picture is variantId null. */
export function KwayriVariantPicker({ id, onSelect, onError, value, by, lang, className, style }) {
  return useMounted('mountVariantPicker', { id, onSelect, onError, value, by, lang, className, style });
}
