// Panel: closeDropdown (#29). setDropdownSize/getDropdownSize/setNavVisible/getNavVisible are not ported (docs/decisions/25-sdk-port-scope.md).
// Placeholder created by #25 so #29 only touches its own files. Everything this module exports is
// re-exported from the package root (`export *` in the barrel); the parity check (#31) catches strays.
// Call the bridge with callBridge() from ./native.
export {};
