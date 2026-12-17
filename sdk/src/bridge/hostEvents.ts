// Host event bus (#30), the TAKX replacement for atak-reactive's intents (`registerAction`, `unregisterAction`,
// `sendBroadcast`). Everything this module exports is re-exported from the package root; all of it is TAKX-only.
// Design, rules and the Phase 3 Java plan: #30.
//
// Events arrive on the runtime's event channel (`takx:__takxHostEvent`, via `on`),
// not a new global. `publishHostEvent` is a plain function and throws bridge errors (callBridge);
// `subscribeHostEvent`/`unsubscribeHostEvent` are subscriptions like `on`/`off` and never throw bridge errors
// (#25).
import type { HostEvent, HostEventListener, HostEventRefusal } from '../types/hostEvents';
import { on, off } from '../events';
import { callBridge, callBridgeOr, inTakxHost, noCoreBridge, onBridgeReady } from './native';
import {
  HOST_EVENT_CHANNEL,
  HOST_NAMESPACE,
  MAX_TOPICS_PER_PANEL,
  REFUSAL_REASONS,
  checkTopic,
  encodePayload,
  namespaceOf,
} from './hostEventRules';

const topics = new Map<string, Set<HostEventListener<unknown>>>();

/**
 * The runtime refused a publish; `reason` says why (`HostEventRefusal`). Not a `BridgeUnavailableError`: the bus
 * works, this event broke a rule (or the page went over its rate). TAKX-only.
 */
export class HostEventRefusedError extends Error {
  readonly topic: string;
  readonly reason: HostEventRefusal;

  constructor(topic: string, reason: HostEventRefusal) {
    super(`[takx-reactive] host event ${topic} refused: ${reason} (#30).`);
    this.name = 'HostEventRefusedError';
    this.topic = topic;
    this.reason = reason;
  }
}

function refusalOf(result: string): HostEventRefusal {
  const reason = result.startsWith('refused:') ? result.slice('refused:'.length) : '';
  return (REFUSAL_REASONS as readonly string[]).includes(reason) ? (reason as HostEventRefusal) : 'unknown';
}

/**
 * Publishes `payload` (any JSON value; `undefined` sends `null`) on `topic`, a `<namespace>/<name>` string. Every
 * page and Java listener subscribed to the topic gets it, this page included (`event.self`), asynchronously:
 * never before this call returns. A paused panel queues it and gets it when it is shown again, if still subscribed
 * (TAKX 0.2, #186).
 *
 * A page may publish on its own plugin's namespace (`<own plugin id>/...`), and on another plugin's inbox
 * (`<other plugin id>/inbox/...`). The runtime stamps the sender; the page can't choose it.
 *
 * Throws, so a page always sees why an event wasn't sent:
 * - `TypeError`: an invalid topic, a `takx/` topic, or a payload JSON can't carry;
 * - `RangeError`: a payload over 64 KiB of JSON;
 * - `HostEventRefusedError` (`.reason`): the runtime refused it, e.g. another plugin's namespace outside its
 *   `inbox/`, or over this panel's limits (100 publishes and 1 MiB of payload a second);
 * - `BridgeUnavailableError`: the bridge can't take the call.
 * TAKX-only; replaces `sendBroadcast(action, extras)`.
 */
export function publishHostEvent(topic: string, payload?: unknown): void {
  checkTopic(topic);
  if (namespaceOf(topic) === HOST_NAMESPACE) {
    throw new TypeError(`[takx-reactive] ${topic}: the '${HOST_NAMESPACE}/' namespace is the host's; pages can't publish on it.`);
  }
  const result = callBridge('publishHostEvent', topic, encodePayload(payload));
  if (result !== 'true') throw new HostEventRefusedError(topic, refusalOf(String(result)));
}

/**
 * Calls `fn` with every event published on `topic` (exact match), by any plugin's page or Java code, or the host.
 * Returns the function that removes it. The first listener for a topic subscribes on the Java side, the last
 * one unsubscribes; subscriptions made before TAKX injects the bridge are made when it does (`takxready`), as `on`
 * does. Never throws a bridge error: on a bridge without the host event bus it warns once and `fn` never fires
 * (`isSupported('subscribeHostEvent')` tells). Throws a `TypeError` for an invalid topic, and a `RangeError` for a
 * new topic beyond 256 per page (the runtime's limit), so a subscription never fails silently.
 * A listener that throws is logged and doesn't stop the others.
 * TAKX-only; replaces `registerAction(action)` plus `on('intentReceived', ...)`.
 */
export function subscribeHostEvent<T = unknown>(topic: string, fn: HostEventListener<T>): () => void {
  checkTopic(topic);
  let set = topics.get(topic);
  if (!set) {
    if (topics.size >= MAX_TOPICS_PER_PANEL) {
      throw new RangeError(
        `[takx-reactive] subscribeHostEvent ${topic}: a page can subscribe to at most ${MAX_TOPICS_PER_PANEL} host event topics.`,
      );
    }
    set = new Set();
    topics.set(topic, set);
    if (topics.size === 1) on(HOST_EVENT_CHANNEL, dispatch);
    nativeSubscribe(topic, true);
  }
  set.add(fn as HostEventListener<unknown>);
  return () => unsubscribeHostEvent(topic, fn);
}

/** Removes a listener added with `subscribeHostEvent`. Idempotent. TAKX-only; replaces `unregisterAction`. */
export function unsubscribeHostEvent<T = unknown>(topic: string, fn: HostEventListener<T>): void {
  const set = topics.get(topic);
  if (!set) return;
  set.delete(fn as HostEventListener<unknown>);
  if (set.size > 0) return;
  topics.delete(topic);
  nativeSubscribe(topic, false);
  if (topics.size === 0) off(HOST_EVENT_CHANNEL, dispatch);
}

function nativeSubscribe(topic: string, subscribe: boolean): void {
  // Inside TAKX before injection: nothing to tell yet; replayed on takxready (as `on` does). A panel without a core
  // bridge (#188) goes on, so callBridgeOr warns once that the host event bus needs it.
  if (!window._takx && inTakxHost() && !noCoreBridge()) return;
  try {
    if (subscribe) callBridgeOr(undefined, 'subscribeHostEvent', topic);
    else callBridgeOr(undefined, 'unsubscribeHostEvent', topic);
  } catch (e) {
    console.error(`[takx-reactive] ${subscribe ? 'subscribeHostEvent' : 'unsubscribeHostEvent'} ${topic} failed:`, e);
  }
}

// The bridge forgets a page's subscriptions just before each injection (PanelBridge.pageLoading), so every
// takxready re-subscribes the current set.
onBridgeReady(() => {
  for (const topic of topics.keys()) nativeSubscribe(topic, true);
});

function isEnvelope(data: unknown): data is HostEvent {
  if (typeof data !== 'object' || data === null) return false;
  const e = data as Record<string, unknown>;
  return (
    typeof e.topic === 'string' &&
    'payload' in e &&
    typeof e.from === 'string' &&
    (typeof e.panel === 'string' || e.panel === null) &&
    typeof e.self === 'boolean'
  );
}

function dispatch(data: unknown): void {
  if (!isEnvelope(data)) {
    console.error('[takx-reactive] dropped a malformed host event:', data);
    return;
  }
  const set = topics.get(data.topic);
  if (!set) return;
  const event: HostEvent = { topic: data.topic, payload: data.payload, from: data.from, panel: data.panel, self: data.self };
  // A copy: a listener may unsubscribe itself (or another) while this runs.
  for (const fn of [...set]) {
    try {
      fn(event);
    } catch (e) {
      console.error(`[takx-reactive] Error in host event listener for ${data.topic}:`, e);
    }
  }
}
