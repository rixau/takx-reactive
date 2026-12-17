// @takx-reactive/sdk, ported from @atak-reactive/sdk@0.5.1 with the same export names and signatures wherever TAKX
// supports the feature (#1). What 0.1.0 ports, drops and defers:
// #25.
//
// Each domain lives in its own module under bridge/, stores/ and hooks/, re-exported through `export *`, so the
// tickets that fill them never edit this file or the barrels. The parity check (#31) catches stray exports.

// Bridge functions (all domains)
export * from './bridge';

// Stores
export * from './stores';

// Event system
export { on, off } from './events';

// React hooks
export * from './hooks';

// TAKX's theme as CSS custom properties (TAKX-only, #52)
export * from './theme';

// Types
export type {
  GeoPoint,
  SelfLocation,
  MarkerOptions,
  MarkerUpdateOptions,
  MarkerIconOptions,
  MapClickEvent,
  ItemSelectedEvent,
  MapItemData,
  MapItemFilter,
  MapGroupData,
  MapItemsChangedEvent,
  AtakEventName,
  AtakEventMap,
  CotEventData,
  CotDispatchTarget,
  CoordinateFormat,
  ShapeOptions,
  CircleOptions,
  EllipseOptions,
  RectangleOptions,
  ShapeUpdateOptions,
} from './types';
export type * from './types/hostEvents';
// A custom bridge's async method (TAKX-only, #189)
export type * from './types/customBridges';
