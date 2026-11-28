// useMapItems, useMapItem, usePluginMarkers, useMapGroups (#26).
// Placeholder created by #25 so #26 only touches its own files. Everything this module exports is
// re-exported from the package root (`export *` in the barrel); the parity check (#31) catches strays.
// Rule: never throw a bridge error from render, effects or subscriptions; use callBridgeOr from ../bridge/native,
// re-read/restart on takxready with onBridgeReady (docs/decisions/25-missing-bridge-methods.md).
export {};
