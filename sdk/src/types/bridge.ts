/**
 * The object the takx-reactive runtime injects as `window._takx` (Java: `dev.atakreactive.takx.bridge.TakxBridge`).
 * Every method is synchronous and runs on TAKX's JavaFX thread. Names match `@atak-reactive/sdk`'s
 * `NativeBridge` where one exists; Phase 2 adds the feature methods.
 */
export interface NativeBridge {
  /** The bridge's version, from version.txt; `unknown` in a build from source, `mock` from the mock bridge. */
  getBridgeVersion(): string;
  /** TAKX version the bridge was compiled against. The TAKX counterpart of atak-reactive's `getBridgeAtakVersion`. */
  getBridgeTakxVersion(): string;
  /** Version of the shared takx-reactive runtime plugin the panel runs on. */
  getRuntimeVersion(): string;
  /** Version of the running TAKX. */
  getTakxVersion(): string;
  subscribe(eventName: string): void;
  unsubscribe(eventName: string): void;
}

declare global {
  interface Window {
    _takx?: NativeBridge;
    /** The runtime's panel object (#8): `isVisible()` is the panel's visibility when the page starts. */
    _takxPanel?: { isVisible(): boolean };
    /** Java pushes events with `window.__atakBridge.emit(event, data)` (same global as `@atak-reactive/sdk`). */
    __atakBridge?: {
      emit(event: string, data: unknown): void;
    };
  }
}
