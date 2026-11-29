// Connection and host info, modelled on atak-reactive's example Home page. The ids and data-* attributes are what
// the page's own checks (checks/phase1.ts) read, so the headless run verifies what is actually on screen.
import type { ReactNode } from 'react';
import { useConnection } from '../connection';

const VERSION_ROWS = [
  ['sdk', 'SDK'],
  ['bridge', 'Bridge'],
  ['bridgeTakx', 'Bridge built for TAKX'],
  ['runtime', 'Runtime'],
  ['takx', 'TAKX'],
] as const;

export function Home() {
  const { info, readyEvents, problems } = useConnection();

  return (
    <div>
      <Section title="Connection">
        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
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
          <span style={{ color: 'var(--takx-color-foreground-muted, #8d99ae)', fontSize: 12 }}>
            {info.native ? `takxready x${readyEvents}` : 'mock bridge (no TAKX)'}
          </span>
        </div>
      </Section>

      {problems.length > 0 && (
        <div
          id="home-version-error"
          role="alert"
          style={{
            padding: 12,
            marginBottom: 12,
            borderRadius: 8,
            background: '#5c1a1a',
            border: '1px solid #ff6b6b',
            color: '#ffd6d6',
            fontSize: 13,
          }}
        >
          <strong style={{ display: 'block', marginBottom: 4 }}>Version mismatch</strong>
          {problems.map((p) => (
            <div key={p}>{p}</div>
          ))}
        </div>
      )}

      <Section title="Versions">
        {VERSION_ROWS.map(([key, label]) => (
          <Row key={key} id={key} label={label} value={info[key]} />
        ))}
      </Section>
    </div>
  );
}

function Section({ title, children }: { title: string; children: ReactNode }) {
  return (
    <div style={{ padding: 12, marginBottom: 12, background: 'var(--takx-color-input-background, #16213e)', borderRadius: 8 }}>
      <h2
        style={{
          fontSize: 12,
          fontWeight: 600,
          color: 'var(--takx-color-foreground-muted, #8d99ae)',
          textTransform: 'uppercase',
          letterSpacing: 1,
          margin: '0 0 8px',
        }}
      >
        {title}
      </h2>
      {children}
    </div>
  );
}

function Row({ id, label, value }: { id: string; label: string; value: string }) {
  return (
    <div style={{ display: 'flex', justifyContent: 'space-between', padding: '3px 0' }}>
      <span style={{ color: 'var(--takx-color-foreground-muted, #8d99ae)', fontSize: 13 }}>{label}</span>
      <span data-version={id} style={{ color: 'var(--takx-color-foreground, #edf2f4)', fontSize: 13, fontFamily: 'monospace' }}>
        {value}
      </span>
    </div>
  );
}
