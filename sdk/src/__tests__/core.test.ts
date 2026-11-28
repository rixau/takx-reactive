import { describe, it, expect, vi, beforeEach } from 'vitest';
import { createMockBridge } from './setup';

function loadModules() {
  return import('../index');
}

beforeEach(() => {
  vi.spyOn(console, 'log').mockImplementation(() => {});
});

describe('location and camera', () => {
  it('getSelfLocation decodes JSON and maps the string null to null', async () => {
    const { getSelfLocation } = await loadModules();
    window._takx = createMockBridge({
      getSelfLocation: () => JSON.stringify({ lat: 1, lng: 2, alt: 3, bearing: 90, speed: 4 }),
    });
    expect(getSelfLocation()).toEqual({ lat: 1, lng: 2, alt: 3, bearing: 90, speed: 4 });
    window._takx = createMockBridge({ getSelfLocation: () => 'null' });
    expect(getSelfLocation()).toBeNull();
  });

  it('getMapCenter decodes JSON and maps the string null to null', async () => {
    const { getMapCenter } = await loadModules();
    window._takx = createMockBridge({ getMapCenter: () => JSON.stringify({ lat: 5, lng: 6 }) });
    expect(getMapCenter()).toEqual({ lat: 5, lng: 6 });
    window._takx = createMockBridge({ getMapCenter: () => 'null' });
    expect(getMapCenter()).toBeNull();
  });

  it('panTo passes zoom 0 when omitted', async () => {
    const panTo = vi.fn();
    window._takx = createMockBridge({ panTo });
    const { panTo: pan } = await loadModules();
    pan(1, 2);
    pan(3, 4, 12);
    expect(panTo.mock.calls).toEqual([
      [1, 2, 0],
      [3, 4, 12],
    ]);
  });

  it('outside any host, answers from the mock', async () => {
    const { getSelfLocation } = await loadModules();
    expect(getSelfLocation()).toMatchObject({ lat: 38.8977, lng: -77.0365 });
  });
});

describe('markers', () => {
  it('addMarker sends JSON, returns the uid and tracks it as managed', async () => {
    const addMarker = vi.fn(() => 'm-1');
    window._takx = createMockBridge({ addMarker });
    const { addMarker: add, getManagedUids } = await loadModules();
    expect(add({ lat: 1, lng: 2, title: 'A' })).toBe('m-1');
    expect(JSON.parse((addMarker.mock.calls as unknown as string[][])[0]![0]!)).toEqual({ lat: 1, lng: 2, title: 'A' });
    expect(getManagedUids().has('m-1')).toBe(true);
  });

  it('addMarker returns null and tracks nothing when the bridge returns null', async () => {
    window._takx = createMockBridge({ addMarker: () => 'null' });
    const { addMarker, getManagedUids } = await loadModules();
    const before = getManagedUids().size;
    expect(addMarker({ lat: 1, lng: 2, title: 'A' })).toBeNull();
    expect(getManagedUids().size).toBe(before);
  });

  it("updateMarker and removeMarker decode 'true'/'false'; removeMarker forgets the uid", async () => {
    const updateMarker = vi.fn(() => 'true');
    window._takx = createMockBridge({ addMarker: () => 'm-2', updateMarker, removeMarker: () => 'true' });
    const { addMarker, updateMarker: update, removeMarker, getManagedUids } = await loadModules();
    addMarker({ lat: 0, lng: 0, title: 'B' });
    expect(update('m-2', { title: 'C' })).toBe(true);
    expect(updateMarker).toHaveBeenCalledWith('m-2', JSON.stringify({ title: 'C' }));
    expect(removeMarker('m-2')).toBe(true);
    expect(getManagedUids().has('m-2')).toBe(false);

    window._takx = createMockBridge({ updateMarker: () => 'false', removeMarker: () => 'false' });
    expect(update('x', {})).toBe(false);
    expect(removeMarker('x')).toBe(false);
  });
});

describe('getPreference', () => {
  it("returns the value, or null for 'null'", async () => {
    const { getPreference } = await loadModules();
    window._takx = createMockBridge({ getPreference: (k: string) => (k === 'a' ? 'v' : 'null') });
    expect(getPreference('a')).toBe('v');
    expect(getPreference('b')).toBeNull();
  });
});

describe('map item reads', () => {
  it("getMapItemsSnapshot, getPluginMarkers and getMapGroups map '[]' and 'null' to []", async () => {
    const { getMapItemsSnapshot, getPluginMarkers, getMapGroups } = await loadModules();
    window._takx = createMockBridge({
      getMapItemsSnapshot: () => 'null',
      getPluginMarkers: () => '[]',
      getMapGroups: () => 'null',
    });
    expect(getMapItemsSnapshot()).toEqual([]);
    expect(getPluginMarkers()).toEqual([]);
    expect(getMapGroups()).toEqual([]);
    window._takx = createMockBridge({
      getMapGroups: () => JSON.stringify([{ name: 'G', childGroups: [], itemCount: 2 }]),
    });
    expect(getMapGroups()).toEqual([{ name: 'G', childGroups: [], itemCount: 2 }]);
  });

  it('getMapItem decodes JSON and null', async () => {
    const { getMapItem } = await loadModules();
    window._takx = createMockBridge({ getMapItem: (uid: string) => (uid === 'a' ? JSON.stringify({ uid: 'a' }) : 'null') });
    expect(getMapItem('a')).toEqual({ uid: 'a' });
    expect(getMapItem('b')).toBeNull();
  });
});
