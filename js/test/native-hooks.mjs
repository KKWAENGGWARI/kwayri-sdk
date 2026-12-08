// node --import ./test/native-hooks.mjs: resolve react-native to the mock and kwayri to its React Native build.
import { registerHooks } from 'node:module';

const mock = new URL('./native-mock.mjs', import.meta.url).href;
const native = new URL('../dist/native.js', import.meta.url).href;
registerHooks({
  resolve(specifier, context, next) {
    if (specifier === 'react-native') return { url: mock, shortCircuit: true };
    if (specifier === '@kwayri/stickers' && context.parentURL?.includes('react-native')) return { url: native, shortCircuit: true };
    return next(specifier, context);
  },
});
