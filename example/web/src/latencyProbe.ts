// The Perf page's latency probe (#103, after atak-reactive's web/src/perf/latencyProbe.ts):
//
// - measureRoundTrips: bridge round trips timed in the page with performance.now(): a sync read (getMapCenter, JS ->
//   Java -> EDT -> back), a queued write (updateMarker returns once TAKX has the write queued) and the same write read
//   back (getMapItem queues behind it on the EDT, so it returns once the write is applied), and event delivery
//   (examplePerf.echo: JS -> Java, then Java's emit -> the page's on('perf-echo') listener).
// - useLatencyProbe: "send -> painted" for the React panel. Java's load generator re-sends the probe marker with the
//   title LAT-<send ms>; when this panel's list shows a new one, it reports three stages relative to the send, all on
//   the wall clock TAKX's JVM shares with its WebView: `bridge` (the mapItemsChanged batch that carried it arrived),
//   `commit` (React committed the list: a layout effect, before the browser paints) and `frame` (the second animation
//   frame after the commit: WebKit has produced the frame with it). The sample isn't finished there: Java ends it at
//   the JFXPanel's next paint on the EDT (PaintClock.java), the same point the native panel's sample ends at, so the
//   desktop WebView's hop into TAKX's window is counted.
import { useLayoutEffect, useRef } from 'react';
import { addMarker, getMapCenter, getMapItem, off, on, removeMarker, updateMarker, type MapItemData } from '@takx-reactive/sdk';
import { perfBridge } from './exampleBridge';
import { probeSent, summarize, type Summary } from './perf/stats';

export interface RoundTrip extends Summary {
  samples: number[];
}

export interface RoundTrips {
  syncRead: RoundTrip;
  queuedWrite: RoundTrip;
  queuedWriteApplied: RoundTrip;
  eventDelivery: RoundTrip;
  error?: string;
}

function trip(samples: number[]): RoundTrip {
  return { ...summarize(samples), samples: samples.map((v) => Math.round(v * 1000) / 1000) };
}

const yieldToHost = () => new Promise<void>((r) => setTimeout(r, 0));

/** Times each kind of bridge round trip `n` times, one after another. */
export async function measureRoundTrips(n: number): Promise<RoundTrips> {
  const read: number[] = [];
  const write: number[] = [];
  const applied: number[] = [];
  const echo: number[] = [];
  let error: string | undefined;
  try {
    for (let i = 0; i < n; i++) {
      const t0 = performance.now();
      getMapCenter();
      read.push(performance.now() - t0);
      await yieldToHost();
    }
    const uid = addMarker({ uid: `takx-reactive-perf-rt-${Date.now()}`, lat: 38.9, lng: -77.03, title: 'perf round trip' });
    if (uid) {
      try {
        for (let i = 0; i < n; i++) {
          const lat = 38.9 + (i + 1) * 1e-5;
          const t0 = performance.now();
          updateMarker(uid, { lat, lng: -77.03 });
          write.push(performance.now() - t0);
          // getMapItem queues behind the write on the EDT: it returns once the write is applied.
          const item = getMapItem(uid);
          if (item && item.lat !== null && Math.abs(item.lat - lat) < 1e-9) applied.push(performance.now() - t0);
          await yieldToHost();
        }
      } finally {
        removeMarker(uid);
      }
    }
    const bridge = perfBridge();
    if (bridge) {
      for (let i = 0; i < n; i++) {
        const seq = `${i}-${Math.random()}`;
        const t0 = performance.now();
        const got = new Promise<number>((resolve, reject) => {
          const timer = setTimeout(() => {
            off('perf-echo', handler);
            reject(new Error('no perf-echo within 5 s'));
          }, 5000);
          const handler = (d: { seq?: string }) => {
            if (d?.seq !== seq) return;
            clearTimeout(timer);
            off('perf-echo', handler);
            resolve(performance.now() - t0);
          };
          on('perf-echo', handler);
        });
        bridge.echo(seq);
        echo.push(await got);
      }
    }
  } catch (e) {
    error = e instanceof Error ? e.message : String(e);
  }
  return { syncRead: trip(read), queuedWrite: trip(write), queuedWriteApplied: trip(applied), eventDelivery: trip(echo), ...(error ? { error } : {}) };
}

/** Time the latest mapItemsChanged batch arrived, and how many have, for every useLatencyProbe. */
let lastBatchAt = 0;
let batches = 0;
on('mapItemsChanged', () => {
  lastBatchAt = Date.now();
  batches += 1;
});

/** One React panel sample as the page sees it, ms after the send (Java adds the paint). */
export interface ReactLatency {
  sent: number;
  bridge: number;
  commit: number;
  frame: number;
  batches: number;
}

/**
 * Reports "send -> painted" for the list `items` the caller renders (it takes the rendered list, so it measures the
 * page's real render and adds no subscription of its own), once per new probe send time.
 */
export function useLatencyProbe(items: readonly MapItemData[], report: (s: ReactLatency) => void): void {
  const last = useRef(0);
  const reportRef = useRef(report);
  reportRef.current = report;
  useLayoutEffect(() => {
    let sent = 0;
    for (const i of items) {
      const s = probeSent(i.title);
      if (s > sent) sent = s;
    }
    if (sent === 0 || sent <= last.current) return;
    last.current = sent;
    const bridge = lastBatchAt - sent;
    const commit = Date.now() - sent;
    const b = batches;
    requestAnimationFrame(() =>
      requestAnimationFrame(() => reportRef.current({ sent, bridge, commit, frame: Date.now() - sent, batches: b })),
    );
  }, [items]);
}
