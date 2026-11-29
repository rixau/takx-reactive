// The example plugin's bridges as the page sees them:
// - window._takx (ExampleBridge.java): the core bridge plus the probe's report-back methods for the runtime checks;
// - window.exampleChecks (ExampleChecksBridge.java): the page check channel, a custom bridge (#10).
export interface ExampleBridge {
  getBridgeVersion(): string;
  pageReady(json: string): void;
  eventReceived(event: string, data: string): void;
}

export interface ChecksBridge {
  /** Before a check run: one "<id> <deadline ms>" line per check the page will run. */
  checksPlanned(runId: string, plan: string): void;
  /** One page check's result. Every argument is a string, so WebKit's JS -> Java conversion is unambiguous. */
  reportCheck(runId: string, id: string, status: string, detail: string, ms: string): void;
  /** The page finished a check run after reporting `count` checks. */
  checksDone(runId: string, count: string): void;
  /** Test page helper (#46): selects map item `uid` through TAKX itself, as a click in TAKX would; '' deselects. */
  selectMapItem?(uid: string): void;
  /** Test page helper (#48): shape `uid` as TAKX holds it (TakxTruth.shape, JSON), or 'null'. */
  shapeTruth?(uid: string): string;
  /** Test page helper (#48): 'add' puts a circle `uid` on the map through TAKX, not the bridge; 'delete' removes it. */
  foreignShape?(op: string, uid: string): string;
  /**
   * Test page helper (#49): CoT `uid` of `type` at (lat, lng) arrives as if from the network, through TAKX's commo
   * receive entry, not the bridge; nothing is sent. 'true' if queued, 'false' outside a headless run.
   */
  receiveCot?(uid: string, type: string, lat: string, lng: string): string;
  /**
   * Test page ground truth (#49): what TAKX's map holds under `uid`, as JSON `{count, lat?, lng?, owner?}`, read from
   * TAKX itself (TakxTruth.cotTrack); 'null' outside a headless run.
   */
  cotTrack?(uid: string): string;
}

declare global {
  interface Window {
    /** The page check channel (ExampleChecksBridge.NAME). Not a reserved name (#10). */
    exampleChecks?: ChecksBridge;
    /** takxready events since the page started, counted by public/takxready-counter.js (runs before the bundle). */
    __exampleTakxreadyCount?: number;
  }
}

export function exampleBridge(): ExampleBridge | undefined {
  return window._takx as unknown as ExampleBridge | undefined;
}

export function checksBridge(): ChecksBridge | undefined {
  return window.exampleChecks;
}
