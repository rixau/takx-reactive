import type { ReactNode } from 'react';
import { useConnection } from '../connection';

const VERSION_ROWS = [
  ['sdk', 'SDK'],
  ['bridge', 'Bridge'],
  ['runtime', 'Runtime'],
  ['takx', 'TAKX'],
] as const;

/** Connection state and versions. Replace it with your own UI; keep the version check somewhere visible. */
export function Home() {
  const { info, readyEvents, problems } = useConnection();

  return (
    <div>
      <Section title="Connection">
        <span
          id="home-status"
          data-connected={info.native}
          style={{
            fontSize: 12,
            padding: '2px 8px',
            borderRadius: 4,
            fontWeight: 600,
            background: info.native ? '#2d6a4f' : '#4a4e69',
            color: '#d8f3dc',
          }}
        >
          {info.native ? 'Connected' : 'Not connected'}
        </span>
        <span style={{ marginLeft: 8, color: 'var(--takx-color-foreground-muted, #8d99ae)', fontSize: 12 }}>
          {info.native ? `takxready x${readyEvents}` : 'no TAKX (plain browser)'}
        </span>
      </Section>

      {problems.length > 0 && (
        <div
          id="home-version-error"
          role="alert"
          style={{ padding: 12, marginBottom: 12, borderRadius: 8, background: '#5c1a1a', color: '#ffd6d6' }}
        >
          <strong style={{ display: 'block', marginBottom: 4 }}>Version mismatch</strong>
          {problems.map((p) => (
            <div key={p}>{p}</div>
          ))}
        </div>
      )}

      <Section title="Versions">
        {VERSION_ROWS.map(([key, label]) => (
          <div key={key} style={{ display: 'flex', justifyContent: 'space-between', padding: '3px 0' }}>
            <span style={{ color: 'var(--takx-color-foreground-muted, #8d99ae)' }}>{label}</span>
            <span data-version={key} style={{ fontFamily: 'monospace' }}>
              {info[key]}
            </span>
          </div>
        ))}
      </Section>
    </div>
  );
}

function Section({ title, children }: { title: string; children: ReactNode }) {
  return (
    <section style={{ padding: 12, marginBottom: 12, background: 'var(--takx-color-input-background, #16213e)', borderRadius: 8 }}>
      <h2 style={{ fontSize: 12, fontWeight: 600, textTransform: 'uppercase', letterSpacing: 1, margin: '0 0 8px' }}>{title}</h2>
      {children}
    </section>
  );
}
