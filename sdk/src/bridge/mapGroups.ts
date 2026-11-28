// Map groups (#26): kept in 0.1.0 by docs/decisions/25-sdk-port-scope.md (TAKX's explorer groups in Phase 3).
// Ported from @atak-reactive/sdk@0.5.1 with the same names and signatures; there `getMapGroups` lives in
// mapItems.ts, which changes nothing for importers (both are re-exported from the package root).
// Plain functions use callBridge() and throw a BridgeUnavailableError when the bridge can't answer
// (docs/decisions/25-missing-bridge-methods.md). Phase 3 bridge methods: see the list at the top of ./core.ts.
import type { MapGroupData } from '../types';
import { callBridge } from './native';

/** The map group tree. */
export function getMapGroups(): MapGroupData[] {
  const raw = callBridge('getMapGroups');
  if (raw === '[]' || raw === 'null') return [];
  return JSON.parse(raw) as MapGroupData[];
}

/**
 * Creates a group, under `parent` when given (else at the root). `true` means accepted, not applied
 * (docs/decisions/0000-write-contract-sync.md).
 */
export function createMapGroup(name: string, parent?: string): boolean {
  return callBridge('createMapGroup', name, parent ?? '') === 'true';
}

/** Removes a group. `true` means accepted, not applied. */
export function removeMapGroup(name: string): boolean {
  return callBridge('removeMapGroup', name) === 'true';
}

/** Shows or hides a group. `true` means accepted, not applied. */
export function setGroupVisible(name: string, visible: boolean): boolean {
  return callBridge('setGroupVisible', name, String(visible)) === 'true';
}
