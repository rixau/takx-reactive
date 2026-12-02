// Settings demo: three typed plugin preferences. TAKX stores every preference as text in this plugin's own store
// (docs/decisions/50-plugin-preference-store.md), so a page converts on the way in and out. They survive a TAKX restart.
import { useState } from 'react';
import { removePreference, usePreference } from '@takx-reactive/sdk';
import { button, color, input, Notice, Row, Section, useAction, useBridgeStatus } from './ui';

export const SETTINGS = { callsign: 'demo.callsign', radius: 'demo.radiusMetres', grid: 'demo.showGrid' } as const;

export function SettingsPage() {
  const blocked = useBridgeStatus('getPreference', 'setPreference', 'removePreference');
  // usePreference re-reads on every preferenceChanged, so the "Stored" rows show what TAKX holds after a write.
  const [callsign, setCallsign] = usePreference(SETTINGS.callsign);
  const [radius, setRadius] = usePreference(SETTINGS.radius);
  const [grid, setGrid] = usePreference(SETTINGS.grid);
  const [draft, setDraft] = useState({ callsign: callsign ?? '', radius: radius ?? '250' });
  const { error, run } = useAction();

  const radiusValue = Number(draft.radius);
  const save = () => {
    setCallsign(draft.callsign);
    if (Number.isFinite(radiusValue)) setRadius(String(radiusValue));
  };
  const reset = () => run(() => Object.values(SETTINGS).forEach((k) => removePreference(k)));

  if (blocked) return <Notice id="settings-blocked">{blocked}</Notice>;

  return (
    <div>
      <Section title="Edit">
        <label style={{ display: 'flex', justifyContent: 'space-between', gap: 8, marginBottom: 6, fontSize: 13 }}>
          Callsign (string)
          <input id="settings-callsign" value={draft.callsign} onChange={(e) => setDraft({ ...draft, callsign: e.target.value })} style={input} />
        </label>
        <label style={{ display: 'flex', justifyContent: 'space-between', gap: 8, marginBottom: 6, fontSize: 13 }}>
          Radius in metres (number)
          <input id="settings-radius" type="number" value={draft.radius} onChange={(e) => setDraft({ ...draft, radius: e.target.value })} style={input} />
        </label>
        <label style={{ display: 'flex', justifyContent: 'space-between', gap: 8, marginBottom: 8, fontSize: 13 }}>
          Show grid (boolean, saved at once)
          <input id="settings-grid" type="checkbox" checked={grid === 'true'} onChange={(e) => setGrid(String(e.target.checked))} />
        </label>
        <div style={{ display: 'flex', gap: 6 }}>
          <button id="settings-save" type="button" style={button} disabled={!Number.isFinite(radiusValue)} onClick={save}>
            Save
          </button>
          <button id="settings-reset" type="button" style={button} onClick={reset}>
            Reset all
          </button>
        </div>
      </Section>

      {error && <Notice>{error}</Notice>}

      <Section title="Stored">
        <Row label={SETTINGS.callsign} data-stored="callsign">{callsign === null ? 'unset' : JSON.stringify(callsign)}</Row>
        <Row label={SETTINGS.radius} data-stored="radius">{radius === null ? 'unset' : Number(radius)}</Row>
        <Row label={SETTINGS.grid} data-stored="grid">{grid === null ? 'unset' : String(grid === 'true')}</Row>
        <p style={{ color: color.muted, fontSize: 12, margin: '6px 0 0' }}>These keys stay across TAKX restarts until you reset them.</p>
      </Section>
    </div>
  );
}
