// Map groups (#26): kept in 0.1.0 by docs/decisions/25-sdk-port-scope.md, on TAKX's Explorer with the differences in
// docs/decisions/47-map-groups-spike.md (flat user groups, no group visibility, groups live as long as their panel).
// Ported from @atak-reactive/sdk@0.5.1 with the same names and signatures; there `getMapGroups` lives in
// mapItems.ts, which changes nothing for importers (both are re-exported from the package root).
// Plain functions use callBridge() and throw a BridgeUnavailableError when the bridge can't answer
// (docs/decisions/25-missing-bridge-methods.md). Phase 3 bridge methods: see the list at the top of ./core.ts.
import type { MapGroupData } from '../types';
import { callBridge } from './native';

/**
 * The map group tree: TAKX's Explorer groups (`Markers`, `Shapes`, `Groups`, ...), every level sorted by name, with
 * `itemCount` the map items directly in a group. Names are TAKX's current names (the user can rename groups).
 */
export function getMapGroups(): MapGroupData[] {
  const raw = callBridge('getMapGroups');
  if (raw === '[]' || raw === 'null') return [];
  return JSON.parse(raw) as MapGroupData[];
}

/**
 * Creates a TAKX user group, which TAKX lists under its Explorer's `Groups`. TAKX user groups are flat, so passing a
 * `parent` returns `false` and creates nothing. Also `false` for an empty name or one this plugin already has. The
 * group lasts as long as the panel that created it (it is removed when the panel is destroyed and isn't saved with
 * TAKX). `true` means accepted, not applied (docs/decisions/0000-write-contract-sync.md).
 */
export function createMapGroup(name: string, parent?: string): boolean {
  return callBridge('createMapGroup', name, parent ?? '') === 'true';
}

/**
 * Removes a group this plugin created (matched by its current name); `false` for any other group. `true` means
 * accepted, not applied.
 */
export function removeMapGroup(name: string): boolean {
  return callBridge('removeMapGroup', name) === 'true';
}

/**
 * TAKX groups have no visibility of their own: this shows or hides **this plugin's own** map items in the group and
 * its subgroups, as they are now. Other plugins' and the user's items never change, and items added to the group
 * later keep their own visibility. `false` when no group has that name. `true` means accepted, not applied.
 *
 * Nothing restores visibility for you: when the panel is destroyed, its markers and non-archived shapes are removed,
 * but the plugin's items that outlive it (archived shapes, items from its other panels) stay hidden until a page calls
 * `setGroupVisible(name, true)` or the user shows them in TAKX's Explorer.
 */
export function setGroupVisible(name: string, visible: boolean): boolean {
  return callBridge('setGroupVisible', name, String(visible)) === 'true';
}
