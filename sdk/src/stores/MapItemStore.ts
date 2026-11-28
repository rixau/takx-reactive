// mapItemStore, matchesFilter (#26), ported from @atak-reactive/sdk@0.5.1.
// Rule (docs/decisions/25-missing-bridge-methods.md): the store never throws a bridge error from a subscription or
// a callback. It reaches the bridge only through callBridgeOr (empty snapshot, no stream when the bridge can't
// answer) and, while it has subscribers, re-seeds and restarts the native stream on every takxready.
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

  constructor() {
    // The runtime injects window._takx after the page's load event (and again after a reload), then dispatches
    // takxready. A store started before that seeded nothing and its startMapItemStream never reached Java (events.ts
    // replays only the `mapItemsChanged` subscription), so seed and start again, and tell subscribers.
    onBridgeReady(() => {
      if (!this.streamActive) return;
      this.seed();
      callBridgeOr(undefined, 'startMapItemStream');
      this.notify(true);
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

    // Re-seed on every restart, not just the first one: the map kept changing while nobody was listening, and a
    // snapshot seeded once per page load would keep serving items deleted since.
    this.seed();

    // Start native event stream
    callBridgeOr(undefined, 'startMapItemStream');

    // Listen for push events
    on('mapItemsChanged', this.handleEvent);
  }

  private maybeStopStream() {
    if (this.subscribers.size > 0 || this.structuralSubscribers.size > 0) return;

    this.streamActive = false;
    off('mapItemsChanged', this.handleEvent);
    callBridgeOr(undefined, 'stopMapItemStream');
  }

  private seed() {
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
