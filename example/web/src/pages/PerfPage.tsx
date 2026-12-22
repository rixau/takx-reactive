// The Perf page (#103), in perf builds only (`@perf`): the harness's scenario (perf/scenario.ts), the bridge round trips (latencyProbe.ts) and the
// map item list the React panel is measured on. Headless sessions drive it from Java (PerfChecks.java,
// `--checks perf`); the Run button runs the page's part of the scenario by hand. "Native panel" opens the Swing control
// (NativePerfPanel.java), which lists the same fields under the same batching, for a side-by-side look.
import { useEffect, useSyncExternalStore } from 'react';
import { useMapItems, type MapItemData } from '@takx-reactive/sdk';
import { perfBridge } from '../exampleBridge';
import { useLatencyProbe } from '../latencyProbe';
import { PERF_UID_PREFIX, abortPageRun, config, perfState, reportLatency, runFromPage, setListed, setSeen, subscribePerf } from '../perf/scenario';
import { fmt, probeSent } from '../perf/stats';

export function PerfPage() {
  const s = useSyncExternalStore(subscribePerf, perfState);
  // Leaving the page mid-run stops it and removes the stand-in's markers.
  useEffect(() => abortPageRun, []);
  const cfg = config();
  const busy = s.running;
  return (
    <div>
      <div style={{ display: 'flex', gap: 8, alignItems: 'center', marginBottom: 8, flexWrap: 'wrap' }}>
        <button type="button" id="perf-run" onClick={runFromPage} disabled={busy} style={{ fontSize: 12 }}>
          Run scenario
        </button>
        <button type="button" id="perf-native-open" onClick={() => perfBridge()?.nativePanel('true')} disabled={!perfBridge()} style={{ fontSize: 12 }}>
          Open native panel
        </button>
        <button type="button" id="perf-native-close" onClick={() => perfBridge()?.nativePanel('false')} disabled={!perfBridge()} style={{ fontSize: 12 }}>
          Close native panel
        </button>
        <span style={{ fontSize: 11, color: 'var(--takx-color-foreground-muted, #8d99ae)' }}>
          {cfg.items} items · {cfg.hz} Hz · phases {cfg.phaseMs / 1000} s · churn {cfg.churnMs / 1000} s
        </span>
      </div>
      <div
        id="perf-status"
        data-phase={s.phase}
        style={{ padding: '8px 10px', marginBottom: 8, borderRadius: 6, background: '#16213e', color: '#edf2f4', fontSize: 13, display: 'flex', justifyContent: 'space-between' }}
      >
        <span>{s.phase === 'ready' ? 'Ready' : s.phase === 'done' ? 'Complete' : `Phase: ${s.phase}`}</span>
        <span style={{ fontFamily: 'monospace', fontSize: 11, color: '#8d99ae' }}>
          {s.subscribed ? 'list mounted' : 'no hook'} · probe {s.reactSamples}
          {s.lastSample ? ` · last frame ${s.lastSample.frame} ms` : ''}
        </span>
      </div>
      {s.roundTrips && (
        <div style={{ fontSize: 11, fontFamily: 'monospace', marginBottom: 8 }}>
          round trips (mean / p95 ms): read {fmt(s.roundTrips.syncRead.mean, 2)} / {fmt(s.roundTrips.syncRead.p95, 2)} · write{' '}
          {fmt(s.roundTrips.queuedWrite.mean, 2)} / {fmt(s.roundTrips.queuedWrite.p95, 2)} · applied {fmt(s.roundTrips.queuedWriteApplied.mean, 2)} /{' '}
          {fmt(s.roundTrips.queuedWriteApplied.p95, 2)} · event {fmt(s.roundTrips.eventDelivery.mean, 2)} / {fmt(s.roundTrips.eventDelivery.p95, 2)}
        </div>
      )}
      {s.subscribed && <MapItemList />}
      <div style={{ marginTop: 8, fontSize: 11, fontFamily: 'monospace', color: '#8d99ae' }}>
        {s.log.map((l, i) => (
          <div key={i}>{l}</div>
        ))}
      </div>
    </div>
  );
}

/** The probe's row first (so it is always on screen), then the rest in the store's order. */
function ordered(items: readonly MapItemData[]): MapItemData[] {
  const probe = items.filter((i) => probeSent(i.title) > 0);
  return probe.length === 0 ? [...items] : [...probe, ...items.filter((i) => probeSent(i.title) === 0)];
}

/**
 * The consumer under test, and what NativePerfPanel mirrors: unfiltered useMapItems() (what most screens use), one row
 * per item with title, position and type, every row rendered.
 */
function MapItemList() {
  const items = useMapItems();
  useLatencyProbe(items, reportLatency);
  const perf = items.filter((i) => i.uid.startsWith(PERF_UID_PREFIX)).length;
  useEffect(() => setSeen(perf), [perf]);
  useEffect(() => setListed(items), [items]);
  useEffect(() => () => setListed([]), []);
  return (
    <div style={{ border: '1px solid #1a2744', borderRadius: 6 }}>
      <div style={{ padding: '6px 10px', fontSize: 12, color: '#8d99ae' }}>{items.length} map items</div>
      {ordered(items).map((m) => (
        <div key={m.uid} style={{ padding: '4px 10px', borderTop: '1px solid #1a2744', display: 'flex', justifyContent: 'space-between', gap: 8, fontSize: 12 }}>
          <span>{m.title}</span>
          <span style={{ fontFamily: 'monospace', fontSize: 11, color: '#8d99ae' }}>
            {m.lat !== null && m.lng !== null ? `${m.lat.toFixed(5)}, ${m.lng.toFixed(5)}` : ''} {m.type}
          </span>
        </div>
      ))}
    </div>
  );
}
