import { createKwayri } from '@kwayri/stickers';
import { KwayriSticker } from '@kwayri/stickers/react';

// Searched on the server (cached in the server's temp folder); the HTML arrives with the stickers in it.
const kwayri = createKwayri({ lang: 'en', origin: process.env.KWAYRI_ORIGIN });

export default async function Page({ searchParams }) {
  const { q = 'congrats' } = await searchParams;
  const stickers = await kwayri.stickers.search(q, { limit: 12 });
  return (
    <main style={{ maxWidth: 640, margin: '0 auto', padding: 16 }}>
      <form><input name="q" defaultValue={q} aria-label="Search stickers" style={{ font: 'inherit', padding: 8, width: '100%' }} /></form>
      <ul style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fill, minmax(120px, 1fr))', gap: 12, listStyle: 'none', padding: 0 }}>
        {stickers.map((s) => (
          <li key={s.id} style={{ textAlign: 'center' }}>
            <KwayriSticker asset={s} size={96} />
            <div>{s.title}</div>
          </li>
        ))}
      </ul>
      <small>{kwayri.attribution().text}</small>
    </main>
  );
}
