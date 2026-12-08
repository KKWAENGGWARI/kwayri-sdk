import { copyFile, mkdir, readFile, rm, writeFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import * as esbuild from 'esbuild';

const root = fileURLToPath(new URL('../', import.meta.url));
const src = (file) => path.join(root, 'src', file);
const out = (file) => path.join(root, 'dist', file);
const { version } = JSON.parse(await readFile(path.join(root, 'package.json'), 'utf8'));

await rm(path.join(root, 'dist'), { recursive: true, force: true });
await mkdir(path.join(root, 'dist'), { recursive: true });

const common = { bundle: true, target: 'es2020', legalComments: 'none', logLevel: 'warning', define: { __VERSION__: JSON.stringify(version) } };
const external = ['react', 'react-native', '@kwayri/stickers', '@react-native-async-storage/async-storage'];

// Metro finds dependencies by literal require('…') calls; keep the optional one literal in the native build.
const literalRequire = {
  name: 'literal-require',
  setup(build) {
    build.onEnd(async (result) => {
      const file = build.initialOptions.outfile;
      const text = await readFile(file, 'utf8');
      await writeFile(file, text.replace(/__require\((["'])@react-native-async-storage\/async-storage\1\)/g, 'require("@react-native-async-storage/async-storage")'));
    });
  },
};

// kwayri/react loads the picker DOM code on demand from dist/picker-dom.js.
const lazyDom = { name: 'lazy-dom', setup(build) { build.onResolve({ filter: /dom[\/]index.js$/ }, () => ({ path: './picker-dom.js', external: true })); } };
// kwayri core loads these on demand (DESIGN.md §4 keeps the core small): the telemetry sender only when telemetry is
// enabled, the search ranking with the first language-file read, the variant manifests with the first variant read (a device
// that only draws still stickers downloads none of them). The ES module builds are one code-split build: web.js, node.js and
// the on-demand files share their common code through chunk-*.js, so an on-demand file carries only its own code (an app
// bundler sees the same modules once). CommonJS builds (require(): Jest, older tools) keep search and variants inline — a
// require() consumer cannot always import() an ES module chunk.
const lazy = (names) => ({ name: 'lazy-core', setup(build) { build.onResolve({ filter: new RegExp(`[\\/](${names})\\.js$`) }, (a) => ({ path: a.path.replace('-core', ''), external: true })); } });
const lazyCjs = lazy('telemetry-core');
const esmCore = {
  entryPoints: { web: src('index.web.js'), node: src('index.node.js'), telemetry: src('telemetry-core.js'), query: src('query.js'), 'variant-data': src('variant-data.js') },
  outdir: out(''), format: 'esm', platform: 'neutral', splitting: true, chunkNames: 'chunk-[hash]', external: ['node:*'], metafile: true,
};

const builds = [
  esmCore,
  { entryPoints: [src('index.web.js')], outfile: out('web.cjs'), format: 'cjs', platform: 'browser', plugins: [lazyCjs] },
  { entryPoints: [src('index.node.js')], outfile: out('node.cjs'), format: 'cjs', platform: 'node', target: 'node18', plugins: [lazyCjs] },
  { entryPoints: [src('index.native.js')], outfile: out('native.js'), format: 'esm', platform: 'neutral', external, plugins: [literalRequire] },
  { entryPoints: [src('react/index.js')], outfile: out('react.js'), format: 'esm', platform: 'browser', external, plugins: [lazyDom], banner: { js: '"use client";' } },
  { entryPoints: [src('react/index.js')], outfile: out('react.cjs'), format: 'cjs', platform: 'browser', external, plugins: [lazyDom], banner: { js: '"use client";' } },
  { entryPoints: [src('dom/index.js')], outfile: out('picker-dom.js'), format: 'esm', platform: 'browser', external },
  { entryPoints: [src('react-native/index.js')], outfile: out('react-native.js'), format: 'esm', platform: 'neutral', external },
  { entryPoints: [src('element/index.js')], outfile: out('element.js'), format: 'esm', platform: 'browser', external },
  { entryPoints: [src('cdn.js')], outfile: out('kwayri.js'), format: 'iife', globalName: 'Kwayri', platform: 'browser', minify: true, alias: { '@kwayri/stickers': src('index.web.js') }, banner: { js: `/*! @kwayri/stickers ${version} | MIT | https://platform.kwayri.ai */` } },
];

const results = await Promise.all(builds.map((options) => esbuild.build({ ...common, ...options })));
// Each source module lives in exactly one ES module output — an on-demand file that copies core code (red team R3-03) fails the build.
const owners = new Map();
for (const [file, { inputs }] of Object.entries(results[builds.indexOf(esmCore)].metafile.outputs)) {
  for (const input of Object.keys(inputs)) owners.set(input, [...(owners.get(input) || []), path.basename(file)]);
}
const copied = [...owners].filter(([, files]) => files.length > 1);
if (copied.length) throw new Error(['ES module outputs copy the same source:', ...copied.map(([i, f]) => `  ${i}: ${f.join(', ')}`)].join('\n'));
// esbuild also writes `import "./chunk-….js"` for a chunk that another imported chunk already loads; with "sideEffects"
// (package.json) an app bundler then warns that it ignores it ([ignored-bare-import], red team R4-03). Drop such a line only
// when an imported chunk already loads that chunk, so every chunk still runs before the code that uses it.
const esmOut = results[builds.indexOf(esmCore)].metafile.outputs;
const deps = (f) => (esmOut[f]?.imports || []).filter((i) => i.kind === 'import-statement').map((i) => i.path);
const loads = (f, seen = new Set()) => { for (const d of deps(f)) if (!seen.has(d)) { seen.add(d); loads(d, seen); } return seen; };
for (const file of Object.keys(esmOut).filter((f) => f.endsWith('.js'))) {
  const text = await readFile(file, 'utf8');
  const next = text.replace(/^import "\.\/(chunk-\w+\.js)";\r?\n/gm, (line, chunk) => {
    const named = (f) => path.basename(f) === chunk;
    return deps(file).some((d) => !named(d) && [...loads(d)].some(named)) ? '' : line;
  });
  if (next !== text) await writeFile(file, next);
}
for (const file of ['index.d.ts', 'react.d.ts', 'react-native.d.ts', 'element.d.ts']) await copyFile(path.join(root, 'types', file), out(file));
console.log(`Built @kwayri/stickers ${version}: core (web, node, react-native), react, react-native, element, kwayri.js.`);
