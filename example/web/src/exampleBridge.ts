// The example plugin's bridges as the page sees them:
// - window._takx (ExampleBridge.java): the core bridge plus the probe's report-back methods for the runtime checks;
// - window.exampleChecks (ExampleChecksBridge.java): the page check channel, a custom bridge (#10);
// - window.examplePerf (perf/PerfBridge.java): the Perf page's channel (#103).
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
  /**
   * Demo check ground truth (#137): `preference` <key> (this plugin's store), `visible` <uid>, `owned` (uids carrying
   * this plugin's owner tag, JSON), `group` <name> (an Explorer group by that name) from TakxTruth, or `inbox` (what
   * the plugin's Java side received on its demo inbox, JSON). 'null' outside a headless run.
   */
  demoTruth?(what: string, arg: string): string;
}

/** The Perf page's channel (PerfBridge.java). Every argument and result is a string. */
export interface PerfBridge {
  /** The harness settings as JSON (PerfConfig). */
  config(): string;
  /** Scenario run `run` entered `phase`: Java tags its samples and pings with it. */
  phase(run: string, phase: string): string;
  /** The load generator: 'create' <n>, 'churn' <hz>, 'stop', 'remove'. 'false' when there is none (outside a headless perf session). */
  load(op: string, arg: string): string;
  /** Java emits `perf-echo {seq}` back. */
  echo(seq: string): string;
  /** A React panel latency sample: ms after the send. */
  latency(sent: string, bridge: string, commit: string, paint: string, batches: string): string;
  /** The page's result for a run Java asked for. */
  result(runId: string, json: string): string;
  /** Shows ('true') or closes the native Swing control panel. */
  nativePanel(open: string): string;
}

declare global {
  interface Window {
    /** The Perf page's channel (PerfBridge.NAME). */
    examplePerf?: PerfBridge;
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

export function perfBridge(): PerfBridge | undefined {
  return window.examplePerf;
}
