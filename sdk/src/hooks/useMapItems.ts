// useMapItems, useMapItem, usePluginMarkers, useMapGroups (#26), ported from @atak-reactive/sdk@0.5.1.
// Rule (docs/decisions/25-missing-bridge-methods.md): never throw a bridge error from render or an effect. The item
// hooks read through mapItemStore, which follows the rule; useMapGroups reads through callBridgeOr and re-reads whenever
// the store re-seeds (takxready, dropDownVisible true).
import { useEffect, useState, useRef, useMemo } from 'react';
import type { MapGroupData, MapItemData, MapItemFilter } from '../types';
import { getManagedUids } from '../bridge/core';
import { callBridgeOr } from '../bridge/native';
import { mapItemStore } from '../stores/MapItemStore';

/**
 * Stabilizes a filter object reference so it only changes when the content changes.
 */
function useStableFilter(filter: MapItemFilter | undefined): MapItemFilter | undefined {
  const serialized = useMemo(() => JSON.stringify(filter), [filter]);
  const ref = useRef(filter);
  const prevSerialized = useRef(serialized);

  if (prevSerialized.current !== serialized) {
    prevSerialized.current = serialized;
    ref.current = filter;
  }

  return ref.current;
}

/**
 * Hook that queries and subscribes to map items matching an optional filter.
 * Returns a live array that updates as items are added, removed, or changed.
 */
export function useMapItems(filter?: MapItemFilter): MapItemData[] {
  const stableFilter = useStableFilter(filter);
  const [items, setItems] = useState<MapItemData[]>([]);

  useEffect(() => {
    return mapItemStore.subscribe(stableFilter, setItems);
  }, [stableFilter]);

  return items;
}

/**
 * Hook that returns a single map item by UID, with live updates.
 */
export function useMapItem(uid: string): MapItemData | null {
  const [item, setItem] = useState<MapItemData | null>(null);

  useEffect(() => {
    return mapItemStore.subscribe(undefined, (allItems) => {
      const found = allItems.find((i) => i.uid === uid) ?? null;
      setItem((prev) => {
        if (prev === found) return prev;
        if (prev === null || found === null) return found;
        if (
          prev.uid === found.uid &&
          prev.lat === found.lat &&
          prev.lng === found.lng &&
          prev.title === found.title &&
          prev.visible === found.visible &&
          prev.type === found.type
        )
          return prev;
        return found;
      });
    });
  }, [uid]);

  return item;
}

function readMapGroups(): MapGroupData[] {
  const raw = callBridgeOr('[]', 'getMapGroups');
  if (raw === '[]' || raw === 'null') return [];
  return JSON.parse(raw) as MapGroupData[];
}

/**
 * Hook that returns the map group tree, refreshing when items are added or removed and when the store re-seeds
 * (`takxready`, panel back on screen).
 * Empty when the bridge can't answer (probe with `isSupported('getMapGroups')`).
 */
export function useMapGroups(): MapGroupData[] {
  const [groups, setGroups] = useState<MapGroupData[]>([]);

  useEffect(() => {
    setGroups(readMapGroups());

    // The store also notifies structural subscribers when it re-seeds (takxready, dropDownVisible true).
    return mapItemStore.subscribeStructural(() => {
      setGroups(readMapGroups());
    });
  }, []);

  return groups;
}

/**
 * Hook that returns items created by this plugin via addMarker(), with live updates.
 */
export function usePluginMarkers(): MapItemData[] {
  const [items, setItems] = useState<MapItemData[]>([]);

  useEffect(() => {
    return mapItemStore.subscribe(undefined, (allItems) => {
      const managed = getManagedUids();
      setItems(allItems.filter((i) => managed.has(i.uid)));
    });
  }, []);

  return items;
}
