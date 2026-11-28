// mapItemStore, matchesFilter (#26), ported from @atak-reactive/sdk@0.5.1.
// Rule (docs/decisions/25-missing-bridge-methods.md): the store never throws a bridge error from a subscription or
// a callback. It reaches the bridge only through callBridgeOr (empty snapshot, no stream when the bridge can't
// answer). While it has subscribers it restarts the native stream and re-seeds on every takxready, and re-seeds
// when the panel comes back on screen (dropDownVisible true).
import type { MapItemData, MapItemFilter, MapItemsChangedEvent } from '../types';
import { on, off } from '../events';
import { callBridgeOr, onBridgeReady } from '../bridge/native';

type ItemCallback = (items: MapItemData[]) => void;
type StructuralCallback = () => void;

interface Subscriber {
  filter: MapItemFilter | undefined;
  callback: ItemCallback;
}

interface StructuralSubscriber {
  callback: StructuralCallback;
}

let idCounter = 0;
function genId(): string {
  return `store_sub_${++idCounter}`;
}

class MapItemStore {
  private items = new Map<string, MapItemData>();
  private subscribers = new Map<string, Subscriber>();
  private structuralSubscribers = new Map<string, StructuralSubscriber>();
  private streamActive = false;

  // Set by a seed and cleared at the end of the current task (a microtask), so a dropDownVisible true handled in
  // the same task as another seed (a takxready, a first subscribe) doesn't seed again. takxready always seeds: the
  // bridge changed. Java's events are separate tasks, so none is skipped by this.
  private seededThisTask = false;

  constructor() {
    // The runtime injects window._takx after the page's load event (and again after a reload), then dispatches
    // takxready. A store started before that seeded nothing and its startMapItemStream never reached Java (events.ts
    // replays only the `mapItemsChanged` subscription), so start again, re-seed and tell subscribers. pageLoading
    // resets Java's stream count before each injection (Phase 3 contract, bridge/core.ts), so this start doesn't
    // double-count.
    onBridgeReady(() => {
      if (!this.streamActive) return;
      callBridgeOr(undefined, 'startMapItemStream');
      this.resync(true);
    });
  }

  subscribe(filter: MapItemFilter | undefined, callback: ItemCallback): () => void {
    const id = genId();
    this.subscribers.set(id, { filter, callback });
    this.ensureStream();

    // Deliver current snapshot immediately
    callback(this.getFiltered(filter));

    return () => {
      this.subscribers.delete(id);
      this.maybeStopStream();
    };
  }

  subscribeStructural(callback: StructuralCallback): () => void {
    const id = genId();
    this.structuralSubscribers.set(id, { callback });
    this.ensureStream();

    return () => {
      this.structuralSubscribers.delete(id);
      this.maybeStopStream();
    };
  }

  getFiltered(filter?: MapItemFilter): MapItemData[] {
    const all = Array.from(this.items.values());
    if (!filter) return all;
    return all.filter((item) => matchesFilter(item, filter));
  }

  getByUid(uid: string): MapItemData | undefined {
    return this.items.get(uid);
  }

  private ensureStream() {
    if (this.streamActive) return;
    this.streamActive = true;

    // Listen first, then start the native stream, then take the snapshot. The start is queued to TAKX's EDT ahead
    // of the snapshot read (0000-write-contract-sync.md), so a change applied between the two is in the snapshot or
    // in the stream, never in neither (atak-reactive took the snapshot first: spec BHV-MI-19). Events that reach
    // the page after the seed are upserts/removals of newer state, applied on top of it.
    on('mapItemsChanged', this.handleEvent);
    on('dropDownVisible', this.handleVisible);
    callBridgeOr(undefined, 'startMapItemStream');

    // Re-seed on every restart, not just the first one: the map kept changing while nobody was listening, and a
    // snapshot seeded once per page load would keep serving items deleted since.
    this.seed();
  }

  private maybeStopStream() {
    if (this.subscribers.size > 0 || this.structuralSubscribers.size > 0) return;

    this.streamActive = false;
    off('mapItemsChanged', this.handleEvent);
    off('dropDownVisible', this.handleVisible);
    callBridgeOr(undefined, 'stopMapItemStream');
  }

  private seed() {
    this.seededThisTask = true;
    queueMicrotask(() => {
      this.seededThisTask = false;
    });
    const raw = callBridgeOr('[]', 'getMapItemsSnapshot');
    // Replace rather than merge: anything removed from the map while we were not listening has to disappear here
    // too, or it lingers forever.
    this.items.clear();
    if (!raw || raw === '[]' || raw === 'null') return;
    const snapshot = JSON.parse(raw) as MapItemData[];
    for (const item of snapshot) {
      this.items.set(item.uid, item);
    }
  }

  /** Re-seed from a fresh snapshot and tell every subscriber; unless `force`, at most once per task. */
  private resync(force = false) {
    if (!force && this.seededThisTask) return;
    this.seed();
    this.notify(true);
  }

  /**
   * The panel is back on screen. While it was off screen (flap collapsed, popped out, TAKX's docking churn) the
   * runtime dropped events instead of queueing them (docs/decisions/8-panel-lifecycle.md), so `mapItemsChanged`
   * batches may be missing: re-seed. Java's stream keeps running while paused, so it isn't restarted. The TAKX form
   * of atak-reactive's `bridgeResumed` re-seed (rixau/atak-reactive#88).
   */
  private handleVisible = (visible: boolean) => {
    if (visible) this.resync();
  };

  private notify(structural: boolean) {
    for (const sub of this.subscribers.values()) {
      sub.callback(this.getFiltered(sub.filter));
    }
    if (structural) {
      for (const sub of this.structuralSubscribers.values()) {
        sub.callback();
      }
    }
  }

  private handleEvent = (event: MapItemsChangedEvent) => {
    let hasStructuralChange = false;

    // Apply removals
    for (const uid of event.removed) {
      if (this.items.delete(uid)) {
        hasStructuralChange = true;
      }
    }

    // Apply updates
    for (const item of event.updated) {
      this.items.set(item.uid, item);
    }

    // Apply additions
    for (const item of event.added) {
      this.items.set(item.uid, item);
      hasStructuralChange = true;
    }

    // Item subscribers always; structural subscribers only on add/remove
    this.notify(hasStructuralChange);
  };

  reset() {
    if (this.streamActive) {
      off('mapItemsChanged', this.handleEvent);
      off('dropDownVisible', this.handleVisible);
      callBridgeOr(undefined, 'stopMapItemStream');
      this.streamActive = false;
    }
    this.items.clear();
    this.subscribers.clear();
    this.structuralSubscribers.clear();
  }
}

export function matchesFilter(item: MapItemData, filter: MapItemFilter): boolean {
  if (filter.type !== undefined) {
    if (filter.type.endsWith('*')) {
      const prefix = filter.type.slice(0, -1);
      if (!item.type.startsWith(prefix)) return false;
    } else {
      if (item.type !== filter.type) return false;
    }
  }

  if (filter.group !== undefined && item.group !== filter.group) return false;
  if (filter.visible !== undefined && item.visible !== filter.visible) return false;

  if (filter.meta) {
    for (const [key, value] of Object.entries(filter.meta)) {
      const itemValue = (item as unknown as Record<string, unknown>)[key];
      if (String(itemValue ?? '') !== value) return false;
    }
  }

  return true;
}

export const mapItemStore = new MapItemStore();
