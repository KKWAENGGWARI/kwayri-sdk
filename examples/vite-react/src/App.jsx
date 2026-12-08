import { useState } from 'react';
import { KwayriPicker, KwayriProvider, KwayriSticker, KwayriVariantPicker } from '@kwayri/stickers/react';
import { resolveVariant } from '@kwayri/stickers';

// A tiny chat: pick a sticker, choose its motion, send. The motion is decided once and stored with the message.
export function App() {
  const [messages, setMessages] = useState([]);
  const [draft, setDraft] = useState(null);

  async function send(stickerId, variantId) {
    const motion = variantId === undefined ? await resolveVariant(stickerId, { animate: 'best' }) : variantId;
    setMessages((list) => [...list, { stickerId, variantId: motion }]);
    setDraft(null);
  }

  return (
    <KwayriProvider origin={import.meta.env.VITE_KWAYRI_ORIGIN}>
      <main style={{ maxWidth: 420, margin: '0 auto', padding: 16, display: 'grid', gap: 12 }}>
        <section style={{ display: 'flex', flexWrap: 'wrap', gap: 8, minHeight: 96 }}>
          {messages.map((m, i) => <KwayriSticker key={i} id={m.stickerId} animate={m.variantId ?? 'off'} size={88} />)}
        </section>
        {draft && (
          <KwayriVariantPicker id={draft} onSelect={({ stickerId, variantId }) => send(stickerId, variantId)} />
        )}
        <KwayriPicker onSelect={(sticker) => (sticker.animated ? setDraft(sticker.id) : send(sticker.id, null))} theme="auto" />
      </main>
    </KwayriProvider>
  );
}
