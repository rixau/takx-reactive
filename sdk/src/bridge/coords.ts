// Coordinates and distance in pure TypeScript, getCoordinateFormat via the bridge (#28). CoordinateFormat lives in types/coords.ts.
// Placeholder created by #25 so #28 only touches its own files. Everything this module exports is
// re-exported from the package root (`export *` in the barrel); the parity check (#31) catches strays.
// Call the bridge with callBridge() from ./native; hooks and stores use callBridgeOr and never throw bridge errors
// (docs/decisions/25-missing-bridge-methods.md).
export {};
