// useDropdownVisible, seeded from window._takxPanel.isVisible() (#29). useDropdownSize (deferred), useNavVisible and useBackHandler (Android-only) are not ported.
// Placeholder created by #25 so #29 only touches its own files. Everything this module exports is
// re-exported from the package root (`export *` in the barrel); the parity check (#31) catches strays.
// Rule: never throw a bridge error from render, effects or subscriptions; use callBridgeOr from ../bridge/native,
// re-read/restart on takxready with onBridgeReady (docs/decisions/25-missing-bridge-methods.md).
export {};
