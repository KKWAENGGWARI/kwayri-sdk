import { createElement as h, useEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react';
import { AppState, FlatList, Image, Linking, PixelRatio, Pressable, ScrollView, StyleSheet, Text, TextInput, View, useColorScheme } from 'react-native';
import { pickFile } from '@kwayri/stickers';
import { clientForLang } from '../client-lang.js';
import { createPickerModel } from '../picker-model.js';
import { pickerText, variantLabel } from '../picker-text.js';
import { usePlayback, useKwayri, useSticker, useVariant, useVersion, warned } from '../react/hooks.js';

export { KwayriProvider, useKwayri, useSticker, useStickerSearch, useVariant } from '../react/hooks.js';

/**
 * Draws one sticker. Pass `id`, or an `asset` you already have.
 * animate: 'off' (default) | 'best' | 'random' | a variantId · by: creatorId · trigger: 'visible' | 'press' ('hover' acts as press) · repeat: 'loop' | 1
 */
export function KwayriSticker({ id, asset: given, size = 96, alt, animate = 'off', by, trigger = 'visible', repeat = 'loop', style, onLoad, onError }) {
  const client = useKwayri();
  const { asset: loaded, status, error } = useSticker(given ? null : id);
  const asset = given || loaded;
  const variant = useVariant(asset?.id || id, animate === true ? 'best' : animate, by);
  const mode = trigger === 'hover' ? 'press' : trigger;
  const playback = usePlayback(variant, { trigger: mode, repeat });
  const still = asset ? pickFile(asset, { size, scale: PixelRatio.get(), animate: false }) : null;
  const file = playback.file || variant?.files.poster || still;
  const [imgLoaded, setImgLoaded] = useState(false);
  useEffect(() => { setImgLoaded(false); }, [file?.url]);
  useEffect(() => {
    if (status === 'withdrawn' && !warned.has(id)) {
      warned.add(id);
      console.warn(`[kwayri] sticker ${id} is no longer available`);
    }
    if ((status === 'withdrawn' || status === 'error') && error) onError?.(error);
  }, [status, error, id]);
  const stickerId = asset?.id;
  const packId = asset?.collection?.id;
  const variantId = variant?.id ?? 0;
  useEffect(() => {
    if (!client.telemetry || !imgLoaded || !stickerId) return undefined;
    let hold = null;
    let done = false;
    const cancel = () => { if (hold) { clearTimeout(hold); hold = null; } };
    const start = () => {
      if (hold || done || AppState.currentState === 'background') return;
      hold = setTimeout(() => {
        hold = null;
        if (done || AppState.currentState === 'background') return;
        done = true;
        client.signal?.('render', { stickerId, packId, variantId });
      }, 1000);
    };
    const sub = AppState.addEventListener('change', (next) => { if (next === 'background') cancel(); else if (next === 'active') start(); });
    start();
    return () => { cancel(); sub?.remove?.(); };
  }, [client, imgLoaded, stickerId, packId, variantId]);
  const box = [{ width: size, height: size }, style];
  if (!file) return h(View, { style: box, testID: `kwayri-sticker-${status}` });
  const image = h(Image, {
    // A new key restarts the animation from its first frame.
    key: playback.file ? `${file.url}#${playback.run}` : file.url,
    source: { uri: file.url },
    style: box,
    resizeMode: 'contain',
    accessible: true,
    accessibilityRole: 'image',
    accessibilityLabel: alt ?? asset?.title ?? '',
    testID: playback.file ? 'kwayri-sticker-playing' : 'kwayri-sticker-still',
    onLoad: () => { setImgLoaded(true); onLoad?.(asset); },
    onError: () => onError?.(Object.assign(new Error('Image failed to load'), { code: 'NETWORK' })),
  });
  return variant && mode === 'press' ? h(Pressable, { onPress: playback.toggle, accessibilityRole: 'button' }, image) : image;
}

/** A row to choose a sticker's motion. `onSelect({ stickerId, variantId })`; the still picture is variantId null. */
export function KwayriVariantPicker({ id, onSelect, value, by, lang, size = 64, style }) {
  const client = useKwayri();
  const version = useVersion(client);
  const [items, setItems] = useState(null);
  const [own, setOwn] = useState(value);
  const selected = value !== undefined ? value : own;
  const t = useMemo(() => pickerText(lang || client.lang), [lang, client, client.lang, version]);
  useEffect(() => {
    if (!id) {
      setItems([]);
      return undefined;
    }
    let live = true;
    setItems((prev) => (prev?.[0]?.stickerId === id ? prev : []));
    Promise.all([client.draw(id).catch(() => null), client.stickers.variants(id, { by }).catch(() => [])]).then(([asset, variants]) => {
      if (!live) return;
      if (!asset) {
        setItems([]);
        return;
      }
      const still = pickFile(asset, { size, scale: PixelRatio.get(), animate: false });
      const packId = asset.collection?.id;
      // A file that did not decode is simply left out — never a crash.
      setItems([
        ...(still ? [{ stickerId: asset.id, variantId: null, packId, url: still.url, label: t('still') }] : []),
        ...variants.filter((v) => v.files.motion).map((v) => ({ stickerId: asset.id, variantId: v.id, packId, url: v.files.motion.url, label: variantLabel(v, t) })),
      ]);
    });
    return () => { live = false; };
  }, [client, id, by, t, size, version]);
  return h(ScrollView, { horizontal: true, showsHorizontalScrollIndicator: false, style: [{ flexGrow: 0 }, style], contentContainerStyle: { gap: 8, padding: 4 } },
    (items || []).map((item) => {
      const on = (selected ?? null) === item.variantId;
      return h(Pressable, {
        key: item.variantId || 'still',
        accessibilityRole: 'button',
        accessibilityLabel: item.label,
        accessibilityState: { selected: on },
        testID: `kwayri-variant-${item.variantId || 'still'}`,
        onPress: () => { setOwn(item.variantId); client.signal?.(item.variantId ? 'variant_pick' : 'pick', { stickerId: item.stickerId, packId: item.packId, variantId: item.variantId ?? 0 }); onSelect?.({ stickerId: item.stickerId, variantId: item.variantId }); },
        style: ({ pressed }) => [s.variant, { width: size, height: size, borderColor: on ? LIGHT.accent : 'transparent', transform: [{ scale: pressed ? 0.94 : 1 }] }],
      }, h(Image, { source: { uri: item.url }, style: s.fill, resizeMode: 'contain' }), on ? h(View, { style: s.check }, h(Text, { style: s.checkMark }, '✓')) : null);
    }));
}

const LIGHT = { bg: '#fff', fg: '#111318', muted: '#6b7080', cell: '#f4f5f8', line: '#e7e8ee', accent: '#3d4df5', chip: '#111318', chipFg: '#fff' };
const DARK = { bg: '#17181c', fg: '#f2f3f6', muted: '#9a9fac', cell: '#23252b', line: '#2e3038', accent: '#8f9bff', chip: '#f2f3f6', chipFg: '#17181c' };

function Clock({ color }) {
  return h(View, { style: [s.clock, { borderColor: color }] },
    h(View, { style: [s.hand, { backgroundColor: color, height: 5, top: 2 }] }),
    h(View, { style: [s.hand, { backgroundColor: color, height: 4, top: 5, left: 7, transform: [{ rotate: '-50deg' }] }] }));
}

function Lens({ color }) {
  return h(View, { style: s.lens },
    h(View, { style: [s.lensRing, { borderColor: color }] }),
    h(View, { style: [s.lensBar, { backgroundColor: color }] }));
}

/** A sticker picker. `onSelect` receives the chosen Asset. Put it in your own sheet or keyboard area. */
export function KwayriPicker({ onSelect, lang, emotions = true, theme = 'light', height = 360, bottomInset = 0, style }) {
  const baseClient = useKwayri();
  const baseVersion = useVersion(baseClient);
  const client = useMemo(() => clientForLang(baseClient, lang), [baseClient, lang, baseClient.lang, baseVersion]);
  const version = useVersion(client);
  const select = useRef(onSelect);
  select.current = onSelect;
  const model = useMemo(() => createPickerModel(client, { emotions, onSelect: (asset) => select.current?.(asset) }), [client, emotions]);
  useEffect(() => { model.start(); return () => model.destroy(); }, [model]);
  const state = useSyncExternalStore(model.subscribe, model.get, model.get);
  const scheme = useColorScheme();
  const c = theme === 'dark' || (theme === 'auto' && scheme === 'dark') ? DARK : LIGHT;
  const t = useMemo(() => pickerText(lang || client.lang), [lang, client, client.lang, version]);
  const [text, setText] = useState('');
  const [width, setWidth] = useState(0);
  const columns = Math.max(3, Math.floor((width - 16) / 76) || 4);
  const cell = width ? (width - 16 - (columns - 1) * 4) / columns : 72;
  const hasRecent = state.recent.length > 0;
  const tabData = useMemo(() => [
    ...(hasRecent ? [{ key: 'recent', label: t('recent'), cover: null }] : []),
    ...state.collections.map((col) => ({ key: col.id, label: t('packLabel', { name: col.name }), cover: col.cover })),
  ], [hasRecent, state.collections, t]);

  const type = (value) => { setText(value); model.type(value); };
  const chip = (label, on, onPress, key) => h(Pressable, { key, onPress, accessibilityRole: 'button', accessibilityState: { selected: on }, style: [s.chip, { borderColor: on ? c.chip : c.line, backgroundColor: on ? c.chip : 'transparent' }] },
    h(Text, { style: [s.chipText, { color: on ? c.chipFg : c.muted }], numberOfLines: 1 }, label));

  let content;
  if (state.phase === 'loading') {
    content = h(View, { style: s.note, accessibilityLabel: t('loading') }, h(View, { style: s.waitRow }, [0, 1, 2, 3].map((i) => h(View, { key: i, style: [s.wait, { width: cell, height: cell, backgroundColor: c.cell }] }))));
  } else if (state.phase === 'error') {
    const code = String(state.error?.code || '');
    const isAppErr = code.startsWith('APP_');
    const titleKey = isAppErr
      ? (code === 'APP_SUSPENDED' ? 'appSuspended' : code === 'APP_ORIGIN_DENIED' ? 'appOriginDenied' : 'appRequired')
      : (code === 'NETWORK' ? 'offline' : 'loadError');
    content = h(View, { style: s.note },
      h(Text, { style: [s.noteTitle, { color: c.fg }] }, t(titleKey)),
      isAppErr
        ? h(Text, { onPress: () => Linking.openURL('https://platform.kwayri.ai/console'), accessibilityRole: 'link', style: { color: c.accent, fontSize: 13, fontWeight: '600' } }, 'platform.kwayri.ai/console')
        : null,
      h(Pressable, { onPress: model.retry, accessibilityRole: 'button', style: [s.retry, { backgroundColor: c.chip }] }, h(Text, { style: { color: c.chipFg, fontWeight: '600' } }, t('retry'))));
  } else if (state.phase === 'empty') {
    const label = state.query || state.emotions.find((e) => e.id === state.emotion)?.label || '';
    content = h(View, { style: s.note },
      h(Text, { style: [s.noteTitle, { color: c.fg }] }, t('noResults', { q: label })),
      state.emotions.length ? h(Text, { style: { color: c.muted } }, t('noResultsHint')) : null,
      h(View, { style: s.wrap }, state.emotions.slice(0, 6).map((e) => chip(e.label, false, () => { setText(''); model.suggest(e.id); }, e.id))));
  } else {
    content = h(FlatList, {
      key: columns,
      data: state.items,
      numColumns: columns,
      keyExtractor: (a) => a.id,
      keyboardShouldPersistTaps: 'handled',
      keyboardDismissMode: 'on-drag',
      columnWrapperStyle: columns > 1 ? { gap: 4 } : undefined,
      contentContainerStyle: { padding: 8, gap: 4, paddingBottom: 8 },
      renderItem: ({ item }) => {
        const thumb = item.files.find((f) => f.preset === 'thumb') || item.files[0];
        return h(Pressable, {
          onPress: () => model.choose(item),
          accessibilityRole: 'button',
          accessibilityLabel: t('stickerLabel', { title: item.title }),
          testID: `kwayri-tile-${item.id}`,
          style: ({ pressed }) => [s.tile, { width: cell, height: cell, backgroundColor: pressed ? c.cell : 'transparent', transform: [{ scale: pressed ? 0.92 : 1 }] }],
        }, thumb ? h(Image, { source: { uri: thumb.url }, style: s.fill, resizeMode: 'contain' }) : null);
      },
    });
  }

  const showTabs = !state.query && !state.emotion && state.collections.length > 0;
  return h(View, { style: [s.frame, { height: height + bottomInset, paddingBottom: bottomInset, backgroundColor: c.bg }, style], onLayout: (e) => setWidth(e.nativeEvent.layout.width) },
    h(View, { style: [s.search, { backgroundColor: c.cell }] },
      h(Lens, { color: c.muted }),
      h(TextInput, { value: text, onChangeText: type, placeholder: t('searchPlaceholder'), placeholderTextColor: c.muted, accessibilityLabel: t('searchLabel'), returnKeyType: 'search', autoCorrect: false, style: [s.input, { color: c.fg }], testID: 'kwayri-search' }),
      text ? h(Pressable, { onPress: () => type(''), accessibilityRole: 'button', hitSlop: 8 }, h(Text, { style: { color: c.muted, fontSize: 13, paddingHorizontal: 8 } }, t('clear'))) : null),
    emotions && state.emotions.length ? h(ScrollView, { horizontal: true, showsHorizontalScrollIndicator: false, keyboardShouldPersistTaps: 'handled', style: s.rowWrap, contentContainerStyle: s.row },
      chip(t('all'), !state.emotion, () => model.feel(null), '_all'),
      ...state.emotions.map((e) => chip(e.label, state.emotion === e.id, () => model.feel(state.emotion === e.id ? null : e.id), e.id))) : null,
    showTabs ? h(FlatList, {
      horizontal: true,
      data: tabData,
      extraData: state.tab,
      keyExtractor: (item) => item.key,
      showsHorizontalScrollIndicator: false,
      initialNumToRender: 10,
      maxToRenderPerBatch: 8,
      windowSize: 3,
      getItemLayout: (_d, index) => ({ length: 46, offset: 46 * index + 10, index }),
      style: [s.rowWrap, { borderBottomWidth: StyleSheet.hairlineWidth, borderColor: c.line }],
      contentContainerStyle: [s.row, { paddingBottom: 0, gap: 2 }],
      renderItem: ({ item }) => h(Pressable, {
        onPress: () => model.open(item.key),
        accessibilityRole: 'tab',
        accessibilityLabel: item.label,
        accessibilityState: { selected: state.tab === item.key },
        testID: `kwayri-tab-${item.key}`,
        style: [s.tab, { borderColor: state.tab === item.key ? c.accent : 'transparent' }],
      }, item.key === 'recent'
        ? h(Clock, { color: state.tab === item.key ? c.accent : c.muted })
        : item.cover
          ? h(Image, { source: { uri: item.cover }, style: [s.cover, { opacity: state.tab === item.key ? 1 : 0.72 }] })
          : null),
    }) : null,
    h(View, { style: s.body }, content),
    h(Text, { onPress: () => Linking.openURL('https://kwayri.ai'), accessibilityRole: 'link', style: [s.credit, { color: c.muted }] }, 'AI sticker by Kwayri'));
}

const s = StyleSheet.create({
  frame: { width: '100%', overflow: 'hidden' },
  search: { flexDirection: 'row', alignItems: 'center', height: 40, marginHorizontal: 10, marginTop: 10, marginBottom: 6, paddingStart: 12, paddingEnd: 4, borderRadius: 12 },
  input: { flex: 1, fontSize: 15, paddingVertical: 0, marginStart: 8 },
  lens: { width: 16, height: 16 },
  lensRing: { width: 12, height: 12, borderRadius: 6, borderWidth: 2 },
  lensBar: { position: 'absolute', width: 2, height: 6, borderRadius: 1, right: 1, bottom: -1, transform: [{ rotate: '-45deg' }] },
  rowWrap: { flexGrow: 0 },
  row: { paddingHorizontal: 10, paddingBottom: 6, gap: 6, alignItems: 'center' },
  wrap: { flexDirection: 'row', flexWrap: 'wrap', justifyContent: 'center', gap: 6 },
  chip: { borderWidth: 1, borderRadius: 999, paddingHorizontal: 12, paddingVertical: 6 },
  chipText: { fontSize: 13, fontWeight: '600' },
  tab: { width: 44, height: 40, alignItems: 'center', justifyContent: 'center', borderBottomWidth: 2 },
  cover: { width: 30, height: 30 },
  clock: { width: 18, height: 18, borderRadius: 9, borderWidth: 2 },
  hand: { position: 'absolute', left: 6, width: 2, borderRadius: 1 },
  body: { flex: 1 },
  tile: { borderRadius: 12, padding: 6 },
  fill: { width: '100%', height: '100%' },
  note: { flex: 1, alignItems: 'center', justifyContent: 'center', gap: 10, padding: 16 },
  noteTitle: { fontWeight: '600', textAlign: 'center' },
  waitRow: { flexDirection: 'row', gap: 4 },
  wait: { borderRadius: 12 },
  retry: { borderRadius: 999, paddingHorizontal: 16, paddingVertical: 8 },
  variant: { borderRadius: 14, borderWidth: 2, padding: 4, backgroundColor: '#f4f5f8' },
  check: { position: 'absolute', top: 3, right: 3, width: 16, height: 16, borderRadius: 8, backgroundColor: '#3d4df5', alignItems: 'center', justifyContent: 'center' },
  checkMark: { color: '#fff', fontSize: 10, fontWeight: '700' },
  credit: { fontSize: 11, textAlign: 'right', paddingHorizontal: 12, paddingTop: 6, paddingBottom: 8 },
});
