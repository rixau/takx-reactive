// Map groups: kept in 0.1.0 by docs/decisions/25-sdk-port-scope.md (#26).
// Placeholder created by #25 so #26 only touches its own files. Everything this module exports is
// re-exported from the package root (`export *` in the barrel); the parity check (#31) catches strays.
// Call the bridge with callBridge() from ./native; hooks and stores use callBridgeOr and never throw bridge errors
// (docs/decisions/25-missing-bridge-methods.md).
export {};
