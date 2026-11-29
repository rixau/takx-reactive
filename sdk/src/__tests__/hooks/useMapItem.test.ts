import { describe, it, expect } from 'vitest';
import { renderHook, act } from '@testing-library/react';
import { createMockBridge } from '../setup';
import { makeMapItem, emitFromNative } from '../helpers';

function loadModules() {
  return import('../../index');
}

describe('useMapItem', () => {
  it('returns item by UID from snapshot', async () => {
    const items = [makeMapItem({ uid: 'target', title: 'Target' })];
    window._takx = createMockBridge({
      getMapItemsSnapshot: () => JSON.stringify(items),
    });

    const { useMapItem } = await loadModules();
    const { result } = renderHook(() => useMapItem('target'));

    expect(result.current).not.toBeNull();
    expect(result.current!.title).toBe('Target');
  });

  it('returns null for unknown UID', async () => {
    window._takx = createMockBridge();

    const { useMapItem } = await loadModules();
    const { result } = renderHook(() => useMapItem('nonexistent'));

    expect(result.current).toBeNull();
  });

  it('updates when tracked item changes', async () => {
    const items = [makeMapItem({ uid: 'moving', lat: 38.0 })];
    window._takx = createMockBridge({
      getMapItemsSnapshot: () => JSON.stringify(items),
    });

    const { useMapItem } = await loadModules();
    const { result } = renderHook(() => useMapItem('moving'));

    act(() => {
      emitFromNative('mapItemsChanged', {
        added: [],
        removed: [],
        updated: [makeMapItem({ uid: 'moving', lat: 39.5 })],
      });
    });

    expect(result.current!.lat).toBe(39.5);
  });

  it('becomes null when tracked item is removed', async () => {
    const items = [makeMapItem({ uid: 'doomed' })];
    window._takx = createMockBridge({
      getMapItemsSnapshot: () => JSON.stringify(items),
    });

    const { useMapItem } = await loadModules();
    const { result } = renderHook(() => useMapItem('doomed'));

    expect(result.current).not.toBeNull();

    act(() => {
      emitFromNative('mapItemsChanged', {
        added: [],
        removed: ['doomed'],
        updated: [],
      });
    });

    expect(result.current).toBeNull();
  });

  // BHV-MI-40 (atak-reactive compared uid/lat/lng/title/visible/type only, so these never reached the hook).
  it.each([
    ['iconUri', { iconUri: 'jar:file:/p.jar!/icons/x.png' }],
    ['remarks', { remarks: 'on station' }],
    ['alt', { alt: 120 }],
    ['points', { points: [{ lat: 1, lng: 2 }] }],
  ])('returns a new object when %s changes', async (_field, change) => {
    const items = [makeMapItem({ uid: 'm' })];
    window._takx = createMockBridge({
      getMapItemsSnapshot: () => JSON.stringify(items),
    });

    const { useMapItem } = await loadModules();
    const { result } = renderHook(() => useMapItem('m'));
    const before = result.current;

    act(() => {
      emitFromNative('mapItemsChanged', { added: [], removed: [], updated: [makeMapItem({ uid: 'm', ...change })] });
    });

    expect(result.current).not.toBe(before);
    expect(result.current).toMatchObject(change);
  });

  it('keeps the previous object when nothing changed', async () => {
    const same = makeMapItem({ uid: 'same', remarks: 'r' });
    const items = [same];
    window._takx = createMockBridge({
      getMapItemsSnapshot: () => JSON.stringify(items),
    });

    const { useMapItem } = await loadModules();
    const { result } = renderHook(() => useMapItem('same'));
    const before = result.current;

    act(() => {
      emitFromNative('mapItemsChanged', { added: [], removed: [], updated: [{ ...same }] });
    });

    expect(result.current).toBe(before);
  });
});
