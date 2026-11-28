import { act, renderHook } from '@testing-library/react';
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import * as sdk from '../index';
import { mapItemStore } from '../index';
import type { MapItemData } from '../types';
import { createMockBridge } from './setup';
import { emitFromNative, makeMapItem } from './helpers';

/**
 * Review round 1 on PR #34:
 * 1. The runtime drops events while the panel is off screen (docs/decisions/8-panel-lifecycle.md), so the store and
 *    the bridge-reading hooks re-read when it comes back (dropDownVisible true), coalesced with a takxready re-seed.
 * 2. The native stream starts before the snapshot is taken, so a change between the two isn't lost.
 */

const nextTask = () => new Promise<void>((r) => setTimeout(r, 0));
const uids = (items: MapItemData[]) => items.map((i) => i.uid).sort();

beforeEach(() => {
  vi.spyOn(console, 'log').mockImplementation(() => {});
  vi.spyOn(console, 'warn').mockImplementation(() => {});
});
afterEach(() => {
  vi.restoreAllMocks();
});

describe('panel back on screen (dropDownVisible true)', () => {
  it('re-seeds the store: a removal dropped while hidden disappears, and subscribers are told', async () => {
    let snapshot = [makeMapItem({ uid: 'a' }), makeMapItem({ uid: 'b' })];
    const startMapItemStream = vi.fn();
    window._takx = createMockBridge({ getMapItemsSnapshot: () => JSON.stringify(snapshot), startMapItemStream });
    const items = vi.fn();
    const structural = vi.fn();
    mapItemStore.subscribe(undefined, items);
    mapItemStore.subscribeStructural(structural);
    expect(uids(items.mock.lastCall![0])).toEqual(['a', 'b']);
    await nextTask();

    emitFromNative('dropDownVisible', false);
    snapshot = [makeMapItem({ uid: 'b' })]; // 'a' removed while hidden: its mapItemsChanged was dropped
    await nextTask();
    emitFromNative('dropDownVisible', true);

    expect(uids(items.mock.lastCall![0])).toEqual(['b']);
    expect(structural).toHaveBeenCalledTimes(1);
    expect(startMapItemStream).toHaveBeenCalledTimes(1); // Java's stream kept running; not restarted
  });

  it('dropDownVisible false does nothing, and an inactive store ignores the panel', async () => {
    const getMapItemsSnapshot = vi.fn(() => '[]');
    window._takx = createMockBridge({ getMapItemsSnapshot });
    const unsub = mapItemStore.subscribe(undefined, vi.fn());
    await nextTask();
    emitFromNative('dropDownVisible', false);
    expect(getMapItemsSnapshot).toHaveBeenCalledTimes(1);
    unsub();
    await nextTask();
    emitFromNative('dropDownVisible', true);
    expect(getMapItemsSnapshot).toHaveBeenCalledTimes(1);
  });

  it('is idempotent: repeated resumes (TAKX docking churn) give the same items, not duplicates', async () => {
    window._takx = createMockBridge({ getMapItemsSnapshot: () => JSON.stringify([makeMapItem({ uid: 'a' })]) });
    const items = vi.fn();
    mapItemStore.subscribe(undefined, items);
    for (let i = 0; i < 3; i++) {
      await nextTask();
      emitFromNative('dropDownVisible', true);
    }
    expect(uids(items.mock.lastCall![0])).toEqual(['a']);
  });

  it('coalesces with takxready in the same task: one snapshot, one start', async () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue('JavaFX/21 TakxReactive/0.1.0');
    mapItemStore.subscribe(undefined, vi.fn());
    await nextTask();

    const getMapItemsSnapshot = vi.fn(() => '[]');
    const startMapItemStream = vi.fn();
    window._takx = createMockBridge({ getMapItemsSnapshot, startMapItemStream });
    window.dispatchEvent(new Event('takxready'));
    emitFromNative('dropDownVisible', true);
    expect(getMapItemsSnapshot).toHaveBeenCalledTimes(1);
    expect(startMapItemStream).toHaveBeenCalledTimes(1);

    // A later resume (another task) re-seeds again.
    await nextTask();
    emitFromNative('dropDownVisible', true);
    expect(getMapItemsSnapshot).toHaveBeenCalledTimes(2);
  });

  it('useMapItems, usePluginMarkers and useMapGroups catch up', async () => {
    let snapshot = [makeMapItem({ uid: 'mine' }), makeMapItem({ uid: 'other' })];
    let groups = [{ name: 'G1', childGroups: [], itemCount: 2 }];
    window._takx = createMockBridge({
      addMarker: () => 'mine',
      getMapItemsSnapshot: () => JSON.stringify(snapshot),
      getMapGroups: () => JSON.stringify(groups),
    });
    sdk.addMarker({ lat: 0, lng: 0, title: 'mine' });
    const all = renderHook(() => sdk.useMapItems());
    const mine = renderHook(() => sdk.usePluginMarkers());
    const g = renderHook(() => sdk.useMapGroups());
    expect(all.result.current).toHaveLength(2);
    expect(mine.result.current).toHaveLength(1);
    await act(nextTask);

    emitFromNative('dropDownVisible', false);
    snapshot = [];
    groups = [];
    await act(nextTask);
    act(() => emitFromNative('dropDownVisible', true));

    expect(all.result.current).toEqual([]);
    expect(mine.result.current).toEqual([]);
    expect(g.result.current).toEqual([]);
    all.unmount();
    mine.unmount();
    g.unmount();
  });

  it('usePreference and useSelfLocation re-read', async () => {
    let pref = 'meters';
    let lat = 1;
    window._takx = createMockBridge({
      getPreference: () => pref,
      getSelfLocation: () => JSON.stringify({ lat, lng: 0, bearing: 0, speed: 0 }),
    });
    const p = renderHook(() => sdk.usePreference('unit'));
    const loc = renderHook(() => sdk.useSelfLocation());
    expect(p.result.current[0]).toBe('meters');
    expect(loc.result.current!.lat).toBe(1);

    emitFromNative('dropDownVisible', false);
    pref = 'feet'; // preferenceChanged and selfLocationChanged dropped while hidden
    lat = 2;
    act(() => emitFromNative('dropDownVisible', true));

    expect(p.result.current[0]).toBe('feet');
    expect(loc.result.current!.lat).toBe(2);
    p.unmount();
    loc.unmount();
  });
});

describe('stream start vs snapshot', () => {
  /**
   * A fake TAKX: the map model, a stream that delivers events as later tasks (Platform.runLater), and one change
   * that the EDT applies right after the first of the store's two calls (start or snapshot). With the snapshot
   * first, the change lands before the stream exists, so it is in neither: a ghost item.
   */
  function fakeTakx(change: (model: Map<string, MapItemData>) => MapItemsChange) {
    const model = new Map<string, MapItemData>([['a', makeMapItem({ uid: 'a' })], ['b', makeMapItem({ uid: 'b' })]]);
    const order: string[] = [];
    let streaming = false;
    let changed = false;
    const afterCall = () => {
      if (changed) return;
      changed = true;
      const ev = change(model);
      if (streaming) setTimeout(() => emitFromNative('mapItemsChanged', ev), 0);
    };
    window._takx = createMockBridge({
      startMapItemStream: () => {
        order.push('start');
        streaming = true;
        afterCall();
      },
      getMapItemsSnapshot: () => {
        order.push('snapshot');
        const raw = JSON.stringify([...model.values()]);
        afterCall();
        return raw;
      },
    });
    return order;
  }
  type MapItemsChange = { added: MapItemData[]; removed: string[]; updated: MapItemData[] };

  it('starts the stream before taking the snapshot', () => {
    const order = fakeTakx(() => ({ added: [], removed: [], updated: [] }));
    mapItemStore.subscribe(undefined, vi.fn());
    expect(order).toEqual(['start', 'snapshot']);
  });

  it('a removal between start and snapshot leaves no ghost', async () => {
    fakeTakx((model) => {
      model.delete('a');
      return { added: [], removed: ['a'], updated: [] };
    });
    const items = vi.fn();
    mapItemStore.subscribe(undefined, items);
    await nextTask();
    expect(uids(items.mock.lastCall![0])).toEqual(['b']);
  });

  it('an update between start and snapshot is not overwritten by older data', async () => {
    fakeTakx((model) => {
      const a = makeMapItem({ uid: 'a', title: 'moved', lat: 40 });
      model.set('a', a);
      return { added: [], removed: [], updated: [a] };
    });
    mapItemStore.subscribe(undefined, vi.fn());
    await nextTask();
    expect(mapItemStore.getByUid('a')).toMatchObject({ title: 'moved', lat: 40 });
  });

  it('on takxready, also starts before the snapshot', () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue('JavaFX/21 TakxReactive/0.1.0');
    mapItemStore.subscribe(undefined, vi.fn());
    const order = fakeTakx(() => ({ added: [], removed: [], updated: [] }));
    window.dispatchEvent(new Event('takxready'));
    expect(order).toEqual(['start', 'snapshot']);
  });
});
