// Picker behaviour without a view: what to show for the current query, feeling and tab.
// The DOM picker and the React Native picker both render this state.
const PAGE = 96;

export function createPickerModel(client, { emotions: withEmotions = true, onSelect } = {}) {
  let state = { phase: 'loading', error: null, items: [], query: '', emotion: null, tab: null, collections: [], emotions: [], recent: [] };
  const listeners = new Set();
  let ticket = 0;
  let typing = null;
  let select = onSelect;

  const set = (patch) => {
    state = { ...state, ...patch };
    listeners.forEach((fn) => fn(state));
  };

  async function load(work) {
    const mine = ++ticket;
    set({ phase: 'loading', error: null });
    try {
      const items = await work();
      if (mine === ticket) set({ phase: items.length ? 'ready' : 'empty', items });
    } catch (error) {
      if (mine === ticket) set({ phase: 'error', error, items: [] });
    }
  }

  async function recentAssets() {
    const found = await Promise.all(state.recent.map((id) => client.draw(id).catch(() => null)));
    return found.filter(Boolean);
  }

  function show() {
    const { query, emotion } = state;
    if (query || emotion) return load(() => client.stickers.search(query, { emotion, limit: PAGE }));
    const tab = state.tab || (state.recent.length ? 'recent' : state.collections[0]?.id);
    if (!tab) return load(async () => []);
    if (tab !== state.tab) set({ tab });
    return load(() => (tab === 'recent' ? recentAssets() : client.stickers.collection(tab).then((c) => c.items)));
  }

  async function start() {
    const mine = ++ticket;
    set({ phase: 'loading', error: null });
    try {
      const [collections, emotions, recent] = await Promise.all([
        client.stickers.collections(),
        withEmotions ? client.stickers.emotions().catch(() => []) : [],
        client.stickers.recent(),
      ]);
      if (mine !== ticket) return;
      set({ collections, emotions, recent });
      show();
    } catch (error) {
      if (mine === ticket) set({ phase: 'error', error });
    }
  }

  const unsubscribe = client.subscribe((event) => {
    if (event.type === 'recent') {
      client.stickers.recent().then((recent) => {
        set({ recent });
        if (state.tab === 'recent' && !state.query && !state.emotion) show();
      });
    } else if (event.type === 'update') {
      // A new catalog or a new device language: wording, chips and pack names follow.
      set({});
      if (withEmotions) client.stickers.emotions().then((emotions) => set({ emotions }), () => {});
      if (state.collections.length) client.stickers.collections().then((collections) => { set({ collections }); show(); }, () => {});
    }
  });

  async function retry() {
    const mine = ++ticket;
    set({ phase: 'loading', error: null });
    await client.refresh?.().catch(() => false);
    if (mine !== ticket) return;
    if (!state.collections.length) return start();
    if (withEmotions && !state.emotions.length) {
      const emotions = await client.stickers.emotions().catch(() => []);
      if (mine !== ticket) return;
      if (emotions.length) set({ emotions });
    }
    return show();
  }

  return {
    get: () => state,
    subscribe(fn) {
      listeners.add(fn);
      return () => listeners.delete(fn);
    },
    start,
    retry,
    /** Typing: waits 120 ms so every key press does not search. */
    type(text) {
      clearTimeout(typing);
      typing = setTimeout(() => {
        const query = String(text).trim();
        if (query !== state.query) { set({ query }); show(); }
      }, 120);
    },
    feel(emotion) {
      clearTimeout(typing);
      set({ emotion: emotion || null });
      show();
    },
    /** From the empty state: drop the query and show one feeling. */
    suggest(emotion) {
      clearTimeout(typing);
      set({ query: '', emotion });
      show();
    },
    open(tab) {
      set({ tab });
      show();
    },
    async choose(asset) {
      let full = asset;
      try {
        full = await client.stickers.get(asset.id);
      } catch (error) {
        if (error?.code === 'WITHDRAWN' || client.isWithdrawn?.(asset.id)) {
          const items = state.items.filter((item) => item.id !== asset.id);
          const recent = state.recent.filter((id) => id !== asset.id);
          set({ items, recent, phase: items.length ? state.phase : 'empty' });
          return;
        }
        /* offline or transient error: keep what the grid had */
      }
      client.stickers.remember(asset.id);
      client.signal?.('pick', { stickerId: asset.id, packId: full?.collection?.id || asset?.collection?.id, variantId: 0 });
      select?.(full);
    },
    onSelect(fn) {
      select = fn;
    },
    destroy() {
      ticket += 1;
      clearTimeout(typing);
      unsubscribe();
      listeners.clear();
    },
  };
}
