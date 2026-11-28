import { createRoot } from 'react-dom/client';
import { act, renderHook } from '@testing-library/react';
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import * as sdk from '../index';
import { BridgeMethodMissingError, BridgeNotReadyError, mapItemStore } from '../index';
import type { BridgeMethod } from '../types';
import { createCoreBridge, createMockBridge } from './setup';
import { emitFromNative, makeMapItem } from './helpers';

/**
 * #26's exports against a bridge that can't answer (docs/decisions/25-missing-bridge-methods.md): plain functions
 * throw BridgeMethodMissingError / BridgeNotReadyError naming the method; hooks and the store return their empty
 * value and keep the React root mounted; the store and hooks catch up on takxready.
 */

const JAVAFX_UA = 'Mozilla/5.0 AppleWebKit (KHTML, like Gecko) JavaFX/21 TakxReactive/0.1.0';

// Each plain function, called with valid arguments, and the bridge method it needs.
const calls: [string, BridgeMethod, () => unknown][] = [
  ['getSelfLocation', 'getSelfLocation', () => sdk.getSelfLocation()],
  ['getMapCenter', 'getMapCenter', () => sdk.getMapCenter()],
  ['panTo', 'panTo', () => sdk.panTo(1, 2)],
  ['addMarker', 'addMarker', () => sdk.addMarker({ lat: 1, lng: 2, title: 't' })],
  ['updateMarker', 'updateMarker', () => sdk.updateMarker('u', { title: 't' })],
  ['removeMarker', 'removeMarker', () => sdk.removeMarker('u')],
  ['getPreference', 'getPreference', () => sdk.getPreference('k')],
  ['setPreference', 'setPreference', () => sdk.setPreference('k', 'v')],
  ['removePreference', 'removePreference', () => sdk.removePreference('k')],
  ['getMapItemsSnapshot', 'getMapItemsSnapshot', () => sdk.getMapItemsSnapshot()],
  ['getMapItem', 'getMapItem', () => sdk.getMapItem('u')],
  ['getPluginMarkers', 'getPluginMarkers', () => sdk.getPluginMarkers()],
  ['startMapItemStream', 'startMapItemStream', () => sdk.startMapItemStream()],
  ['stopMapItemStream', 'stopMapItemStream', () => sdk.stopMapItemStream()],
  ['setItemMeta', 'setItemMeta', () => sdk.setItemMeta('u', 'k', 'v')],
  ['setItemMetaDouble', 'setItemMetaDouble', () => sdk.setItemMetaDouble('u', 'k', 1)],
  ['setItemMetaBool', 'setItemMetaBool', () => sdk.setItemMetaBool('u', 'k', true)],
  ['getItemMeta', 'getItemMeta', () => sdk.getItemMeta('u', 'k')],
  ['setMarkerIcon', 'setMarkerIcon', () => sdk.setMarkerIcon('u', { iconUri: 'x' })],
  ['getMapGroups', 'getMapGroups', () => sdk.getMapGroups()],
  ['createMapGroup', 'createMapGroup', () => sdk.createMapGroup('g')],
  ['removeMapGroup', 'removeMapGroup', () => sdk.removeMapGroup('g')],
  ['setGroupVisible', 'setGroupVisible', () => sdk.setGroupVisible('g', true)],
];

let warn: { mock: { calls: unknown[][] } };

beforeEach(() => {
  vi.spyOn(console, 'log').mockImplementation(() => {});
  warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
});
afterEach(() => {
  vi.restoreAllMocks();
});

function catchError(fn: () => unknown): unknown {
  try {
    fn();
  } catch (e) {
    return e;
  }
  return undefined;
}

describe('plain functions against a bridge without the method (TAKX before Phase 3)', () => {
  it.each(calls)('%s throws BridgeMethodMissingError naming %s', (_name, method, call) => {
    window._takx = createCoreBridge({ getBridgeVersion: () => '0.1.0' });
    const err = catchError(call);
    expect(err).toBeInstanceOf(BridgeMethodMissingError);
    expect((err as BridgeMethodMissingError).method).toBe(method);
    expect((err as Error).message).toContain(`bridge has no ${method}`);
  });

  it.each(calls)('%s throws BridgeNotReadyError inside TAKX before injection', (_name, method, call) => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(JAVAFX_UA);
    const err = catchError(call);
    expect(err).toBeInstanceOf(BridgeNotReadyError);
    expect((err as BridgeNotReadyError).method).toBe(method);
  });

  it('removeMarker that fails keeps the uid managed; getManagedUids never calls the bridge', () => {
    window._takx = createMockBridge({ addMarker: () => 'keep-me' });
    sdk.addMarker({ lat: 0, lng: 0, title: 'k' });
    window._takx = createCoreBridge();
    expect(() => sdk.removeMarker('keep-me')).toThrow(BridgeMethodMissingError);
    expect(sdk.getManagedUids().has('keep-me')).toBe(true);
  });
});

function Panel() {
  const loc = sdk.useSelfLocation();
  const [pref, setPref] = sdk.usePreference('unit');
  const items = sdk.useMapItems();
  const item = sdk.useMapItem('x');
  const mine = sdk.usePluginMarkers();
  const groups = sdk.useMapGroups();
  return (
    <div>
      <span id="sibling">still here</span>
      <span id="loc">{loc ? 'loc' : 'none'}</span>
      <span id="pref">{pref ?? 'none'}</span>
      <span id="counts">{`${items.length},${item ? 1 : 0},${mine.length},${groups.length}`}</span>
      <button id="set" onClick={() => setPref('feet')} />
    </div>
  );
}

describe('hooks against a bridge without the method', () => {
  it('render their empty values, keep the root mounted, and the preference setter does not throw', async () => {
    window._takx = createCoreBridge();
    const host = document.createElement('div');
    document.body.appendChild(host);
    const root = createRoot(host);
    await act(async () => root.render(<Panel />));

    expect(host.querySelector('#sibling')).not.toBeNull();
    expect(host.querySelector('#loc')!.textContent).toBe('none');
    expect(host.querySelector('#pref')!.textContent).toBe('none');
    expect(host.querySelector('#counts')!.textContent).toBe('0,0,0,0');

    await act(async () => (host.querySelector('#set') as HTMLButtonElement).click());
    // Not optimistically shown: nothing stored it.
    expect(host.querySelector('#pref')!.textContent).toBe('none');

    const messages = warn.mock.calls.map((c) => String(c[0]));
    for (const m of ['getSelfLocation', 'getPreference', 'setPreference', 'getMapItemsSnapshot', 'startMapItemStream', 'getMapGroups']) {
      expect(messages.filter((x) => x.includes(`bridge has no ${m}`)), m).toHaveLength(1);
    }
    await act(async () => root.unmount());
    host.remove();
  });
});

describe('takxready replay', () => {
  it('the store re-seeds, re-sends startMapItemStream and notifies subscribers once the bridge arrives', async () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(JAVAFX_UA);
    const items = vi.fn();
    const structural = vi.fn();
    mapItemStore.subscribe({ type: 'a-f-*' }, items);
    mapItemStore.subscribeStructural(structural);
    expect(items).toHaveBeenLastCalledWith([]);

    const startMapItemStream = vi.fn();
    const subscribe = vi.fn();
    window._takx = createMockBridge({
      startMapItemStream,
      subscribe,
      getMapItemsSnapshot: () =>
        JSON.stringify([makeMapItem({ uid: 'f', type: 'a-f-G' }), makeMapItem({ uid: 'h', type: 'a-h-G' })]),
    });
    window.dispatchEvent(new Event('takxready'));

    expect(startMapItemStream).toHaveBeenCalledTimes(1);
    expect(subscribe).toHaveBeenCalledWith('mapItemsChanged'); // events.ts's replay
    expect(items.mock.lastCall![0].map((i: { uid: string }) => i.uid)).toEqual(['f']);
    expect(structural).toHaveBeenCalledTimes(1);

    emitFromNative('mapItemsChanged', { added: [makeMapItem({ uid: 'f2', type: 'a-f-A' })], removed: [], updated: [] });
    expect(items.mock.lastCall![0]).toHaveLength(2);
  });

  it('the store does not start a stream on takxready when nobody subscribes', () => {
    const startMapItemStream = vi.fn();
    window._takx = createMockBridge({ startMapItemStream });
    window.dispatchEvent(new Event('takxready'));
    expect(startMapItemStream).not.toHaveBeenCalled();
  });

  it('useSelfLocation, usePreference and useMapGroups re-read on takxready', async () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(JAVAFX_UA);
    const loc = renderHook(() => sdk.useSelfLocation());
    const pref = renderHook(() => sdk.usePreference('unit'));
    const groups = renderHook(() => sdk.useMapGroups());
    expect(loc.result.current).toBeNull();
    expect(pref.result.current[0]).toBeNull();
    expect(groups.result.current).toEqual([]);

    window._takx = createMockBridge({
      getSelfLocation: () => JSON.stringify({ lat: 1, lng: 2, bearing: 0, speed: 0 }),
      getPreference: () => 'meters',
      getMapGroups: () => JSON.stringify([{ name: 'G', childGroups: [], itemCount: 0 }]),
    });
    await act(async () => window.dispatchEvent(new Event('takxready')));

    expect(loc.result.current).toEqual({ lat: 1, lng: 2, bearing: 0, speed: 0 });
    expect(pref.result.current[0]).toBe('meters');
    expect(groups.result.current).toEqual([{ name: 'G', childGroups: [], itemCount: 0 }]);
    loc.unmount();
    pref.unmount();
    groups.unmount();
  });
});
