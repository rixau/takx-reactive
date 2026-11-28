// Shapes (#27), ported from @atak-reactive/sdk@0.5.1 with the same names and signatures. Plain functions: they call
// the bridge with callBridge() and throw a BridgeUnavailableError when it can't answer
// (docs/decisions/25-missing-bridge-methods.md).
//
// Phase 3 "Shapes" needs these NativeBridge methods (ShapesBridge in types/bridge.ts): addShape, addCircle,
// addEllipse, addRectangle, updateShape, removeShape, getPluginShapes. getManagedShapeUids needs none (it is a
// page-side set). Host contract notes for Phase 3: docs/decisions/27-shapes-and-cot-port.md.
import type {
  ShapeOptions,
  CircleOptions,
  EllipseOptions,
  RectangleOptions,
  ShapeUpdateOptions,
  MapItemData,
} from '../types';
import { callBridge } from './native';

const managedShapeUids = new Set<string>();

function track(raw: string): string | null {
  if (raw === 'null') return null;
  managedShapeUids.add(raw);
  return raw;
}

/** Draws a polyline or polygon (`closed`). Returns the new uid, or null when the host refused it. */
export function addShape(options: ShapeOptions): string | null {
  return track(callBridge('addShape', JSON.stringify(options)));
}

/** Draws a circle; `radius` in metres. Returns the new uid, or null. */
export function addCircle(options: CircleOptions): string | null {
  return track(callBridge('addCircle', JSON.stringify(options)));
}

/** Draws an ellipse; `width` and `length` in metres, `angle` in degrees. Returns the new uid, or null. */
export function addEllipse(options: EllipseOptions): string | null {
  return track(callBridge('addEllipse', JSON.stringify(options)));
}

/** Draws a rectangle from its four corners. Returns the new uid, or null. */
export function addRectangle(options: RectangleOptions): string | null {
  return track(callBridge('addRectangle', JSON.stringify(options)));
}

/** Changes a shape's style or geometry. True when the host accepted the change. */
export function updateShape(uid: string, options: ShapeUpdateOptions): boolean {
  return callBridge('updateShape', uid, JSON.stringify(options)) === 'true';
}

/**
 * Removes a shape. True when the host found it and accepted the removal. The uid leaves `getManagedShapeUids()`
 * once the host has answered, whatever the answer; if the call throws (no bridge, or a bridge without
 * `removeShape`) the set is unchanged. TAKX difference: atak-reactive removes it before calling, and its host
 * removes any map item with that uid, markers and routes included; a takx-reactive host removes shapes only.
 */
export function removeShape(uid: string): boolean {
  const removed = callBridge('removeShape', uid) === 'true';
  managedShapeUids.delete(uid);
  return removed;
}

/**
 * Uids this page's `add*` calls returned and `removeShape` hasn't removed. A local cache: shapes deleted in TAKX
 * itself stay in it, and a page reload empties it. The live set, not a copy.
 */
export function getManagedShapeUids(): ReadonlySet<string> {
  return managedShapeUids;
}

/** Shapes this plugin created that are still on the map. */
function getPluginShapes(): MapItemData[] {
  const raw = callBridge('getPluginShapes');
  if (raw === '[]') return [];
  return JSON.parse(raw) as MapItemData[];
}
void getPluginShapes;
