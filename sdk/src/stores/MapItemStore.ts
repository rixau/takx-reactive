// mapItemStore, matchesFilter (#26). Give the store a reset() for tests: __tests__/setup.ts calls reset() on every store export that has one.
// Placeholder created by #25 so #26 only touches its own files. Everything this module exports is
// re-exported from the package root (`export *` in the barrel); the parity check (#31) catches strays.
// Rule: never throw a bridge error from render, effects or subscriptions; use callBridgeOr from ../bridge/native,
// re-read/restart on takxready with onBridgeReady (docs/decisions/25-missing-bridge-methods.md).
export {};
