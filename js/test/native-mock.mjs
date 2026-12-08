// A small stand-in for react-native so the RN components run under react-test-renderer in Node.
// The real runtime is checked on devices (examples/rn).
import { createElement as h } from 'react';

const host = (name) => {
  const C = ({ children, ...props }) => h(name, props, children);
  C.displayName = name;
  return C;
};
export const View = host('View');
export const Text = host('Text');
export const TextInput = host('TextInput');
export const ScrollView = host('ScrollView');
export const Image = Object.assign(host('Image'), { prefetch: async () => true });
export function Pressable({ children, style, ...props }) {
  return h('Pressable', { ...props, style: typeof style === 'function' ? style({ pressed: false }) : style }, children);
}
export function FlatList({ data, renderItem, keyExtractor, ...props }) {
  return h('FlatList', props, data.map((item, index) => h('Cell', { key: keyExtractor(item) }, renderItem({ item, index }))));
}
export const StyleSheet = { create: (s) => s, hairlineWidth: 1 };
export const PixelRatio = { get: () => 2 };
export const Linking = { openURL: async () => {} };
const appListeners = new Set();
export const AppState = {
  currentState: 'active',
  addEventListener(_type, fn) {
    appListeners.add(fn);
    return { remove() { appListeners.delete(fn); } };
  },
  __setState(next) {
    AppState.currentState = next;
    for (const fn of [...appListeners]) fn(next);
  },
};
export const useColorScheme = () => 'light';
