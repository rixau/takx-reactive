// Events demo: the host event bus on this plugin's own inbox, and TAKX's theme tokens as live swatches.
import { useState } from 'react';
import { THEME_TOKENS, publishHostEvent, useHostEventCallback, useTheme, type HostEvent } from '@takx-reactive/sdk';
import { button, color, input, Notice, Section, useAction, useBridgeStatus } from './ui';

// `<plugin id>/inbox/...`: this plugin's inbox. Its own pages and Java code may publish here, and so may other
// plugins, so the list shows who sent each message (`from` is stamped by the runtime, never by the sender). The
// example's Java side listens here too (ExamplePlugin.DEMO_INBOX).
export const INBOX = 'takx-reactive-example/inbox/demo';

export function EventsPage() {
  const blocked = useBridgeStatus('publishHostEvent', 'subscribeHostEvent');
  const [text, setText] = useState('hello');
  const [received, setReceived] = useState<{ n: number; e: HostEvent<{ text: string }> }[]>([]);
  const { error, run } = useAction();
  const theme = useTheme();

  useHostEventCallback<{ text: string }>(INBOX, (e) => setReceived((r) => [{ n: (r[0]?.n ?? 0) + 1, e }, ...r].slice(0, 10)));

  return (
    <div>
      <Section title={`Host event bus: ${INBOX}`}>
        {blocked ? (
          <Notice id="events-blocked">{blocked}</Notice>
        ) : (
          <div style={{ display: 'flex', gap: 6 }}>
            <input id="events-text" aria-label="Message" value={text} onChange={(e) => setText(e.target.value)} style={{ ...input, flex: 1 }} />
            <button id="events-publish" type="button" style={button} onClick={() => run(() => publishHostEvent(INBOX, { text }))}>
              Publish
            </button>
          </div>
        )}
        {error && <Notice>{error}</Notice>}
        {received.map(({ n, e }) => (
          <div key={n} data-received={e.payload?.text} style={{ fontSize: 12, padding: '3px 0', borderTop: `1px solid ${color.border}` }}>
            {e.payload?.text} <span style={{ color: color.muted }}>from {e.from}{e.self ? ' (this page)' : e.panel ? ` (${e.panel})` : ' (Java)'}</span>
          </div>
        ))}
      </Section>

      <Section title={`Theme (${theme.dark === null ? 'outside TAKX' : theme.dark ? 'dark' : 'light'})`}>
        <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fill, minmax(150px, 1fr))', gap: 6 }}>
          {THEME_TOKENS.map((token) => (
            <div key={token} data-token={token} data-value={theme.tokens[token] ?? ''} style={{ display: 'flex', alignItems: 'center', gap: 6, fontSize: 11 }}>
              <span
                style={{
                  width: 18,
                  height: 18,
                  flexShrink: 0,
                  borderRadius: 3,
                  border: `1px solid ${color.border}`,
                  background: token.startsWith('--takx-color') ? `var(${token})` : 'transparent',
                }}
              />
              <span style={{ minWidth: 0, overflowWrap: 'anywhere' }}>
                {token.replace('--takx-', '')}
                <br />
                <span style={{ color: color.muted, fontFamily: 'monospace' }}>{theme.tokens[token] ?? 'unset'}</span>
              </span>
            </div>
          ))}
        </div>
      </Section>
    </div>
  );
}
