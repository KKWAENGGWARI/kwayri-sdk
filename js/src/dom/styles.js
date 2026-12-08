// Picker and sticker styles. Every color is a custom property the host page can override.
export const PICKER_CSS = `
.kw-picker{--kw-bg:#fff;--kw-fg:#111318;--kw-muted:#6b7080;--kw-cell:#f4f5f8;--kw-line:#e7e8ee;--kw-accent:#3d4df5;--kw-chip:#111318;--kw-chip-fg:#fff;
display:flex;flex-direction:column;box-sizing:border-box;width:100%;contain:inline-size;height:var(--kw-height,360px);min-height:220px;background:var(--kw-bg);color:var(--kw-fg);
font:14px/1.4 system-ui,-apple-system,'Segoe UI','Noto Sans',sans-serif;border-radius:var(--kw-radius,16px);overflow:hidden;color-scheme:light}
.kw-picker[data-theme=dark]{--kw-bg:#17181c;--kw-fg:#f2f3f6;--kw-muted:#9a9fac;--kw-cell:#23252b;--kw-line:#2e3038;--kw-accent:#8f9bff;--kw-chip:#f2f3f6;--kw-chip-fg:#17181c;color-scheme:dark}
@media (prefers-color-scheme:dark){.kw-picker[data-theme=auto]{--kw-bg:#17181c;--kw-fg:#f2f3f6;--kw-muted:#9a9fac;--kw-cell:#23252b;--kw-line:#2e3038;--kw-accent:#8f9bff;--kw-chip:#f2f3f6;--kw-chip-fg:#17181c;color-scheme:dark}}
.kw-picker *{box-sizing:border-box}
.kw-picker [hidden]{display:none!important}
.kw-picker button{font:inherit;color:inherit;cursor:pointer}
.kw-picker :focus-visible{outline:2px solid var(--kw-accent);outline-offset:2px}
.kw-search{display:flex;align-items:center;gap:8px;margin:10px 10px 6px;padding:0 6px 0 12px;height:40px;border-radius:12px;background:var(--kw-cell)}
.kw-search svg{flex:none;width:18px;height:18px;fill:none;stroke:var(--kw-muted);stroke-width:2;stroke-linecap:round}
.kw-search input{flex:1;min-width:0;height:100%;border:0;background:none;color:inherit;font:inherit;font-size:15px;outline:none}
.kw-search input::-webkit-search-cancel-button{display:none}
.kw-search input:focus-visible{outline:none}
.kw-clear{border:0;background:none;color:var(--kw-muted);padding:6px 8px;border-radius:8px;font-size:13px}
.kw-clear[hidden]{display:none}
.kw-row{display:flex;gap:6px;overflow-x:auto;scrollbar-width:none;padding:2px 10px 6px;flex:none}
.kw-row::-webkit-scrollbar{display:none}
.kw-chip{flex:none;border:0;border-radius:999px;padding:6px 12px;background:none;box-shadow:inset 0 0 0 1px var(--kw-line);color:var(--kw-muted);font-weight:600;font-size:13px;white-space:nowrap;transition:background-color .18s,color .18s,box-shadow .18s}
.kw-chip[aria-pressed=true]{background:var(--kw-chip);color:var(--kw-chip-fg);box-shadow:none}
.kw-tabs{gap:2px;padding-bottom:0;border-bottom:1px solid var(--kw-line)}
.kw-tab{flex:none;display:grid;place-items:center;width:44px;height:40px;border:0;background:none;border-bottom:2px solid transparent;margin-bottom:-1px;transition:border-color .18s}
.kw-tab[aria-selected=true]{border-bottom-color:var(--kw-accent)}
.kw-tab img{width:30px;height:30px;object-fit:contain;transition:transform .18s}
.kw-tab[aria-selected=false] img{opacity:.72}
.kw-tab svg{width:20px;height:20px;fill:none;stroke:var(--kw-muted);stroke-width:2;stroke-linecap:round}
.kw-tab[aria-selected=true] svg{stroke:var(--kw-accent)}
.kw-body{flex:1;min-height:0;overflow-y:auto;overscroll-behavior:contain;padding:8px 8px 4px}
.kw-grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(var(--kw-cell-size,72px),1fr));gap:4px}
.kw-tile{position:relative;aspect-ratio:1;border:0;border-radius:12px;background:none;padding:6px;transition:background-color .15s,transform .15s}
.kw-tile:hover{background:var(--kw-cell)}
.kw-tile:active{transform:scale(.92)}
.kw-tile img{width:100%;height:100%;object-fit:contain;display:block}
.kw-tile.is-wait{background:var(--kw-cell);animation:kw-pulse 1.1s ease-in-out infinite}
@keyframes kw-pulse{50%{opacity:.55}}
.kw-note{display:flex;flex-direction:column;align-items:center;justify-content:center;gap:10px;min-height:100%;padding:16px;text-align:center;color:var(--kw-muted)}
.kw-note b{color:var(--kw-fg);font-weight:600;overflow-wrap:anywhere}
.kw-picker .kw-note a{color:var(--kw-accent);text-decoration:underline;text-underline-offset:2px}
.kw-note .kw-row{flex-wrap:wrap;justify-content:center;overflow:visible}
.kw-picker .kw-retry{border:0;border-radius:999px;padding:8px 16px;background:var(--kw-chip);color:var(--kw-chip-fg);font-weight:600}
.kw-credit{flex:none;display:block;padding:6px 12px 8px;color:var(--kw-muted);font-size:11px;text-align:end;text-decoration:none;letter-spacing:.01em}
.kw-credit:hover{color:var(--kw-fg)}
`;

export const STICKER_CSS = `.kw-sticker{display:inline-block;object-fit:contain;vertical-align:middle}.kw-sticker.is-empty{visibility:hidden}`;
