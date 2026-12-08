// Provider and hooks shared by kwayri/react and kwayri/react-native.
import { createContext, createElement as h, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import { chooseVariant, createKwayri, defaultKwayri, playFile } from '@kwayri/stickers';

const KwayriContext = createContext(null);
export const warned = new Set();

/** Optional. Without a provider, components use one shared client with the device language. */
export function KwayriProvider({ client, appId, lang, origin, apiKey, telemetry, children }) {
  const telKey = typeof telemetry === 'object' && telemetry
    ? `${telemetry.enabled}|${telemetry.project || ''}|${telemetry.endpoint || ''}|${telemetry.source || ''}`
    : String(telemetry ?? '');
  const own = useMemo(() => (client ? null : createKwayri({ appId, lang, origin, key: apiKey, telemetry })), [client, appId, lang, origin, apiKey, telKey]);
  useEffect(() => () => own?.close(), [own]);
  return h(KwayriContext.Provider, { value: client || own }, children);
}

export function useKwayri() {
  return useContext(KwayriContext) || defaultKwayri();
}

export function useVersion(client) {
  const [version, setVersion] = useState(0);
  useEffect(() => client.subscribe((event) => { if (event.type === 'update') setVersion((v) => v + 1); }), [client]);
  return version;
}

/** { asset, status: 'loading' | 'ready' | 'withdrawn' | 'error', error } */
export function useSticker(id) {
  const client = useKwayri();
  const version = useVersion(client);
  const [state, setState] = useState({ asset: null, status: id ? 'loading' : 'error', error: null });
  useEffect(() => {
    if (!id) {
      setState((s) => (s.asset === null && s.status === 'error' && s.error === null ? s : { asset: null, status: 'error', error: null }));
      return undefined;
    }
    let live = true;
    setState((s) => (s.asset?.id === id ? s : { asset: null, status: 'loading', error: null }));
    const fail = (error) => live && setState({ asset: null, status: error.code === 'WITHDRAWN' ? 'withdrawn' : 'error', error });
    // Drawing needs no language file: the pack detail carries the title in every language (docs/DELIVERY.md 3.2).
    client.draw(id).then((asset) => live && setState({ asset, status: 'ready', error: null }), fail);
    return () => { live = false; };
  }, [client, id, version]);
  return state;
}

/** { results, status: 'idle' | 'loading' | 'ready' | 'error', error } */
export function useStickerSearch(query, { emotion, limit = 48 } = {}) {
  const client = useKwayri();
  const version = useVersion(client);
  const [state, setState] = useState({ results: [], status: 'idle', error: null });
  useEffect(() => {
    if (!(query && String(query).trim()) && !emotion) {
      setState({ results: [], status: 'idle', error: null });
      return undefined;
    }
    let live = true;
    setState((s) => ({ ...s, status: 'loading' }));
    client.stickers.search(query, { emotion, limit }).then(
      (results) => live && setState({ results, status: 'ready', error: null }),
      (error) => live && setState({ results: [], status: 'error', error }),
    );
    return () => { live = false; };
  }, [client, query, emotion, limit, version]);
  return state;
}


const isOff = (animate) => animate == null || animate === false || animate === 'off';

/** The variant to draw for `animate` (best | random | off | variantId), or null for the still picture. */
export function useVariant(id, animate = 'off', by) {
  const client = useKwayri();
  const version = useVersion(client);
  const [variant, setVariant] = useState(null);
  const picked = useRef(null);
  useEffect(() => {
    if (!id || isOff(animate)) {
      setVariant(null);
      return undefined;
    }
    let live = true;
    client.stickers.variants(id, { by }).then((list) => {
      if (!live) return;
      // random is decided once per mounted sticker; later updates keep the same motion while it exists.
      const keep = animate === 'random' && list.some((v) => v.id === picked.current);
      const chosen = keep ? picked.current : chooseVariant(list, { animate });
      if (animate === 'random') picked.current = chosen;
      setVariant(list.find((v) => v.id === chosen) || null);
    }, () => live && setVariant(null));
    return () => { live = false; };
  }, [client, id, animate, by, version]);
  return variant;
}

/** When the variant moves: trigger visible | hover | press, repeat 'loop' | 1 (docs/ASSET.md §6.2). */
export function usePlayback(variant, { trigger = 'visible', repeat = 'loop', visible = true } = {}) {
  const once = String(repeat) === '1';
  const [run, setRun] = useState(0);
  const [playing, setPlaying] = useState(false);
  const played = useRef(false);
  const timer = useRef(null);
  const start = useCallback(() => {
    if (!variant) return;
    clearTimeout(timer.current);
    played.current = true;
    setRun((r) => r + 1);
    setPlaying(true);
    // Without a play-once file, show the loop for one cycle and return to the still picture.
    if (once && !variant.files.once && variant.durationMs) timer.current = setTimeout(() => setPlaying(false), variant.durationMs);
  }, [variant, once]);
  const stop = useCallback(() => {
    if (once) return;
    clearTimeout(timer.current);
    setPlaying(false);
  }, [once]);
  useEffect(() => {
    clearTimeout(timer.current);
    played.current = false;
    setRun(0);
    setPlaying(false);
  }, [variant?.id, once, trigger]);
  useEffect(() => {
    if (!variant || trigger !== 'visible') return;
    if (visible) { if (!(once && played.current)) start(); } else stop();
  }, [variant, trigger, visible, once, start, stop]);
  useEffect(() => () => clearTimeout(timer.current), []);
  return {
    file: playing ? playFile(variant, { repeat }) : null,
    run,
    playing,
    start,
    stop,
    toggle: () => (playing && !once ? stop() : start()),
  };
}
