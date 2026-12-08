// React Native: AsyncStorage when the app has it (optional), the platform image cache for pictures.
import { AppState, Image } from 'react-native';

function asyncStorage() {
  try {
    // Optional dependency: Metro skips a missing module required inside try/catch.
    const mod = require('@react-native-async-storage/async-storage');
    // v3 opens its own database; v1/v2 share the app's default store (keys start with kw1:).
    const store = typeof mod?.createAsyncStorage === 'function' ? mod.createAsyncStorage('kwayri') : mod?.default || mod;
    return store?.getItem ? { get: (k) => store.getItem(k), set: (k, v) => store.setItem(k, v), delete: (k) => store.removeItem(k) } : null;
  } catch {
    return null;
  }
}

export const nativeEnv = {
  source: 'native_sdk',
  isDev: () => typeof __DEV__ !== 'undefined' && Boolean(__DEV__),
  storage: (options) => (options.storage !== undefined ? options.storage : asyncStorage()),
  media: () => ({
    src: (url) => Promise.resolve(url),
    peek: (url) => url,
    warm: (url) => Image.prefetch(url),
  }),
  languages: () => {
    try { return [Intl.DateTimeFormat().resolvedOptions().locale]; } catch { return []; }
  },
  onForeground(fn) {
    let last = AppState.currentState;
    const sub = AppState.addEventListener('change', (next) => {
      if (next === 'active' && last !== 'active') fn();
      last = next;
    });
    return () => sub?.remove?.();
  },
  onBackground(fn) {
    let last = AppState.currentState;
    const sub = AppState.addEventListener('change', (next) => {
      if (next === 'background' && last !== 'background') fn();
      last = next;
    });
    return () => sub?.remove?.();
  },
};
