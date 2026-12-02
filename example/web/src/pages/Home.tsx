// Connection, host info and what TAKX is doing now, modelled on atak-reactive's example Home page. The ids and data-*
// attributes are what the page's own checks (checks/phase1.ts) read, so the headless run verifies what is on screen.
import { formatCoordinate, useMapEvent, useSelfLocation } from '@takx-reactive/sdk';
import { useConnection } from '../connection';
import { color, Row, Section } from './ui';

const VERSION_ROWS = [
  ['sdk', 'SDK'],
  ['bridge', 'Bridge'],
  ['bridgeTakx', 'Bridge built for TAKX'],
  ['runtime', 'Runtime'],
  ['takx', 'TAKX'],
] as const;

const where = (p: { lat: number; lng: number } | null) => (p ? formatCoordinate(p.lat, p.lng) : '—');

export function Home() {
  const { info, readyEvents, problems } = useConnection();
  // Hooks never throw: before takxready (or on a bridge without the method) they hold null.
  const self = useSelfLocation();
  const click = useMapEvent('mapClick');
  const selected = useMapEvent('itemSelected');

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
              background: info.native ? color.accent : color.border,
              color: info.native ? color.onAccent : color.fg,
            }}
          >
            {info.native ? 'Connected' : 'Not connected'}
          </span>
          <span style={{ color: color.muted, fontSize: 12 }}>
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

      <Section title="TAKX now">
        <Row label="Self location" data-home="self">{where(self)}</Row>
        <Row label="Last map click" data-home="click">{click ? where(click) : 'click the map'}</Row>
        <Row label="Selected item" data-home="selected">{selected?.uid ? `${selected.title || selected.uid} (${selected.type})` : 'select an item on the map'}</Row>
      </Section>

      <Section title="Versions">
        {VERSION_ROWS.map(([key, label]) => (
          <Row key={key} label={label} data-version={key}>
            {info[key]}
          </Row>
        ))}
      </Section>

      <p id="home-guide" style={{ color: color.muted, fontSize: 12, margin: 0 }}>
        Try <b>Map</b> to drop and remove markers, <b>Settings</b> for plugin preferences, <b>Events</b> for the host event
        bus and TAKX's theme, and <b>Test</b> to run every SDK check.
      </p>
    </div>
  );
}
