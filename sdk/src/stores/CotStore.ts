// cotStore (#27), ported from @atak-reactive/sdk@0.5.1 (same public methods: subscribe, subscribeRaw, reset).
// Rule: never throw a bridge error from a subscription; the native stream starts and stops through callBridgeOr and
// restarts on takxready (docs/decisions/25-missing-bridge-methods.md). Phase 3 bridge methods: startCotStream,
// stopCotStream and the `cotReceived` event (bridge/cot.ts).
import type { CotEventData, NativeBridge } from '../types';
import { on, off } from '../events';
import { callBridgeOr, hasBridgeMethod, onBridgeReady } from '../bridge/native';
import { mockBridge } from '../mock';

type CotCallback = (items: CotEventData[]) => void;
type CotRawCallback = (event: CotEventData) => void;

interface CotSubscriber {
  filter: { type?: string } | undefined;
  callback: CotCallback;
}

let subIdCounter = 0;

/** The bridge a startCotStream call would reach and run on, or null when it can't (missing method, not injected). */
function streamBridge(): NativeBridge | null {
  if (!hasBridgeMethod('startCotStream')) return null;
  return window._takx ?? mockBridge;
}

/**
 * Inbound CoT, latest event per uid. Starts the host's CoT stream with its first subscriber (filtered or raw) and
 * stops it after the last one leaves. The cache is never evicted (`stale` isn't honoured), as in atak-reactive.
 *
 * TAKX: the runtime injects `window._takx` after the page's load event, so a subscriber can arrive first. Then
 * nothing is started (one warning), and the stream starts on `takxready`. It starts at most once per bridge, so a
 * repeated `takxready` doesn't raise the host's reference count, and it is stopped only if it was started.
 */
class CotStore {
  private items = new Map<string, CotEventData>();
  private subscribers = new Map<string, CotSubscriber>();
  private rawCallbacks = new Set<CotRawCallback>();
  private streamActive = false;
  /** The bridge startCotStream was called on, or null when the native stream isn't running. */
  private startedOn: NativeBridge | null = null;
  private stopReadyListener: (() => void) | null = null;

  subscribe(filter: { type?: string } | undefined, callback: CotCallback): () => void {
    const id = `cot_sub_${++subIdCounter}`;
    this.subscribers.set(id, { filter, callback });
    this.ensureStream();

    callback(this.getFiltered(filter));

    return () => {
      this.subscribers.delete(id);
      this.maybeStopStream();
    };
  }

  subscribeRaw(callback: CotRawCallback): () => void {
    this.rawCallbacks.add(callback);
    this.ensureStream();

    return () => {
      this.rawCallbacks.delete(callback);
      this.maybeStopStream();
    };
  }

  private getFiltered(filter?: { type?: string }): CotEventData[] {
    const all = Array.from(this.items.values());
    if (!filter?.type) return all;
    const typeFilter = filter.type;
    if (typeFilter.endsWith('*')) {
      const prefix = typeFilter.slice(0, -1);
      return all.filter((item) => item.type.startsWith(prefix));
    }
    return all.filter((item) => item.type === typeFilter);
  }

  private ensureStream(): void {
    if (this.streamActive) return;
    this.streamActive = true;

    on('cotReceived', this.handleEvent);
    this.startNative();
    this.stopReadyListener = onBridgeReady(this.handleReady);
  }

  /** Starts the native stream on the current bridge unless it already runs there. Never throws a bridge error. */
  private startNative(): void {
    const bridge = streamBridge();
    if (bridge !== null && bridge === this.startedOn) return;
    // Warns once when the bridge can't answer; started again on takxready.
    callBridgeOr(undefined, 'startCotStream');
    this.startedOn = bridge;
  }

  private handleReady = (): void => {
    if (this.streamActive) this.startNative();
  };

  private stopNative(): void {
    if (this.startedOn === null) return;
    this.startedOn = null;
    callBridgeOr(undefined, 'stopCotStream');
  }

  private maybeStopStream(): void {
    if (!this.streamActive) return;
    if (this.subscribers.size > 0 || this.rawCallbacks.size > 0) return;

    this.streamActive = false;
    off('cotReceived', this.handleEvent);
    this.stopReadyListener?.();
    this.stopReadyListener = null;
    this.stopNative();
  }

  private handleEvent = (batch: CotEventData[]): void => {
    for (const event of batch) {
      this.items.set(event.uid, event);

      for (const cb of this.rawCallbacks) {
        cb(event);
      }
    }

    for (const sub of this.subscribers.values()) {
      sub.callback(this.getFiltered(sub.filter));
    }
  };

  /** Stops the stream and forgets every subscriber and cached event. For tests. */
  reset(): void {
    this.subscribers.clear();
    this.rawCallbacks.clear();
    this.maybeStopStream();
    this.items.clear();
  }
}

export const cotStore = new CotStore();
