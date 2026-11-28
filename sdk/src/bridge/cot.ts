// CoT send (#27), ported from @atak-reactive/sdk@0.5.1 with the same names and signatures. Plain functions: they
// call the bridge with callBridge() and throw a BridgeUnavailableError when it can't answer
// (docs/decisions/25-missing-bridge-methods.md). startCotStream/stopCotStream stay internal: only cotStore
// (stores/CotStore.ts) calls them, through callBridgeOr.
//
// Phase 3 "CoT send and receive" needs these NativeBridge methods (CotBridge in types/bridge.ts): sendCot,
// sendCotToContacts, startCotStream, stopCotStream, and the `cotReceived` event (a JSON array of CotEventData).
// Host contract notes for Phase 3: docs/decisions/27-shapes-and-cot-port.md.
import type { CotEventData, CotDispatchTarget } from '../types';
import { callBridge } from './native';

/** Above this, an outbound `stale` can't be "seconds from now" (it would be over 30 years): it's an epoch time. */
const STALE_SECONDS_LIMIT = 1e9;

const staleWarned = new Set<string>();

/** Warns (once per function) when `stale` is an epoch time: the host would read it as seconds from now. */
function warnIfAbsoluteStale(event: CotEventData, fn: string): void {
  if (typeof event?.stale === 'number' && event.stale > STALE_SECONDS_LIMIT && !staleWarned.has(fn)) {
    staleWarned.add(fn);
    console.warn(
      `[takx-reactive] ${fn}: stale ${event.stale} looks like an epoch time. On send, stale is whole seconds from ` +
        `now (default 300); received events carry it as epoch ms. Set stale before re-sending a received event.`,
    );
  }
}

/**
 * Sends a CoT event. `dispatch`: `'external'` to the network, `'internal'` to this TAKX only (as if received),
 * `'both'`. True when the host accepted it; any error is `false`.
 *
 * Outbound fields, as in atak-reactive's host: `uid`, `type`, `lat`, `lng` are required; `how` defaults to
 * `h-g-i-g-o`, `alt` to 0. `stale` is **whole seconds from now** (default 300), unlike a received event's epoch
 * ms; above 1e9 the host rejects the event (`false`). `time` is the host's clock. Of `detail`, `contact` and
 * `__group` are sent; top-level `callsign`/`team` are not.
 */
export function sendCot(event: CotEventData, dispatch: CotDispatchTarget): boolean {
  warnIfAbsoluteStale(event, 'sendCot');
  return callBridge('sendCot', JSON.stringify(event), dispatch) === 'true';
}

/**
 * Sends a CoT event over the network to the given contact uids only (not processed locally). Contact uids are
 * the uids of the contacts' own CoT (a `cotReceived` event's or a map item's `uid`); 0.1.0 has no contacts store.
 * True when the host accepted it. Same outbound fields as `sendCot`.
 */
export function sendCotToContacts(event: CotEventData, contactUids: string[]): boolean {
  warnIfAbsoluteStale(event, 'sendCotToContacts');
  return callBridge('sendCotToContacts', JSON.stringify(event), JSON.stringify(contactUids)) === 'true';
}
