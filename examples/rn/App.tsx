import { useState } from 'react';
import { ScrollView, StatusBar, StyleSheet, Text, View } from 'react-native';
import { SafeAreaProvider, useSafeAreaInsets } from 'react-native-safe-area-context';
import { resolveVariant } from '@kwayri/stickers';
import { KwayriPicker, KwayriProvider, KwayriSticker, KwayriVariantPicker } from '@kwayri/stickers/react-native';
import { ORIGIN } from './config';

type Message = { stickerId: string; variantId: string | null };

// A tiny chat: pick a sticker (choose its motion when it has one) and send it.
// The motion is decided once when sending and kept in the message, so it plays the same everywhere.
function Chat() {
  const insets = useSafeAreaInsets();
  const [messages, setMessages] = useState<Message[]>([]);
  const [draft, setDraft] = useState<string | null>(null);

  async function send(stickerId: string, variantId?: string | null) {
    const motion = variantId === undefined ? await resolveVariant(stickerId, { animate: 'best' }) : variantId;
    setMessages((list) => [...list, { stickerId, variantId: motion }]);
    setDraft(null);
  }

  return (
    <View style={[styles.screen, { paddingTop: insets.top }]}>
      <ScrollView style={styles.thread} contentContainerStyle={styles.messages} testID="thread">
        {messages.length === 0 && <Text style={styles.hint}>Kwayri stickers</Text>}
        {messages.map((m, i) => (
          <KwayriSticker key={i} id={m.stickerId} animate={m.variantId ?? 'off'} size={112} />
        ))}
      </ScrollView>
      {draft && <KwayriVariantPicker id={draft} onSelect={({ stickerId, variantId }) => send(stickerId, variantId)} style={styles.variants} />}
      <KwayriPicker
        onSelect={(sticker) => (sticker.animated ? setDraft(sticker.id) : send(sticker.id, null))}
        height={340}
        bottomInset={insets.bottom}
        theme="auto"
      />
    </View>
  );
}

export default function App() {
  return (
    <SafeAreaProvider>
      <StatusBar barStyle="dark-content" />
      <KwayriProvider origin={ORIGIN}>
        <Chat />
      </KwayriProvider>
    </SafeAreaProvider>
  );
}

const styles = StyleSheet.create({
  screen: { flex: 1, backgroundColor: '#f4f5f8' },
  thread: { flex: 1 },
  messages: { flexDirection: 'row', flexWrap: 'wrap', gap: 8, padding: 16, alignItems: 'flex-end' },
  hint: { color: '#8a8f9c', fontSize: 15 },
  variants: { paddingHorizontal: 12, paddingBottom: 8 },
});
