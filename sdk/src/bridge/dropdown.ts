// Panel: closeDropdown (#29). setDropdownSize/getDropdownSize (deferred) and setNavVisible/getNavVisible
// (Android-only) are not ported (docs/decisions/25-sdk-port-scope.md).
import { callBridgeOr } from './native';

/**
 * Close the panel: in TAKX, collapse/hide the docked panel this page runs in (Phase 3 bridge method). A no-op when
 * the bridge can't do it (no `closeDropdown` before Phase 3, or `window._takx` not injected yet), as
 * `@atak-reactive/sdk`'s optional `closeDropdown?.()` is on older bridges; it logs one warning instead of throwing
 * (docs/decisions/29-panel-hooks.md). Probe with `isSupported('closeDropdown')`.
 */
export function closeDropdown(): void {
  callBridgeOr(undefined, 'closeDropdown');
}
