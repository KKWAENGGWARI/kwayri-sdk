// The one-line script: <script src="https://platform.kwayri.ai/sdk/kwayri.js"></script>
// Registers <kwayri-sticker>, <kwayri-asset>, <kwayri-picker>, <kwayri-variant-picker> and exposes window.Kwayri.
// Optional settings on the script tag: data-lang="ja", data-origin="https://your.mirror", data-telemetry="on".
import { configure } from './index.web.js';
import { defineElements } from './element/define.js';

// Settings first, then the elements — elements already in the page upgrade right away and start loading.
const script = typeof document !== 'undefined' ? document.currentScript : null;
const d = script?.dataset;
const telemetry = d?.telemetry === 'on' || d?.telemetry === 'true'
  ? (d.telemetryProject || d.telemetryEndpoint ? { enabled: true, project: d.telemetryProject || undefined, endpoint: d.telemetryEndpoint || undefined } : true)
  : d?.telemetry === 'off' || d?.telemetry === 'false' ? false : undefined;
const init = {};
if (d?.appId) init.appId = d.appId;
if (d?.lang) init.lang = d.lang;
if (d?.origin) init.origin = d.origin;
if (d?.apiKey) init.key = d.apiKey;
if (telemetry !== undefined) init.telemetry = telemetry;
if (Object.keys(init).length) configure(init);
defineElements();

export * from './index.web.js';
export { defineElements };
