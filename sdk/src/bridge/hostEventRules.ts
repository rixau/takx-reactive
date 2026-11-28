// Internal: the host event bus's wire rules, shared by bridge/hostEvents.ts and the mock. Not re-exported (the
// barrel doesn't list this module). The runtime (Phase 3) enforces the same rules and is the authority; the SDK
// checks them first so a mistake fails at the call site, with a message, in a browser too.
// docs/decisions/30-host-event-bus.md.

/** The event-channel name the runtime delivers host events on (`window.__atakBridge.emit(name, envelope)`). */
export const HOST_EVENT_CHANNEL = '__takxHostEvent';

/** Largest payload, as UTF-8 bytes of its JSON text. */
export const MAX_PAYLOAD_BYTES = 64 * 1024;

/** Longest topic, in characters. */
export const MAX_TOPIC_LENGTH = 200;

/** Publishes a page may make per second, per panel; the rest are refused. */
export const MAX_PUBLISHES_PER_SECOND = 100;

/** Namespace reserved for events the host (takx-reactive's runtime) publishes. Pages may subscribe, not publish. */
export const HOST_NAMESPACE = 'takx';

/** `<namespace>/<name>`: the namespace is a plugin id (the `ReactivePanel.builder` owner) or `takx`. */
const TOPIC = /^[A-Za-z0-9][A-Za-z0-9._-]{0,63}\/[A-Za-z0-9][A-Za-z0-9._:/-]*$/;

/** Throws a `TypeError` naming the rule when `topic` isn't a valid host event topic. */
export function checkTopic(topic: unknown): asserts topic is string {
  if (typeof topic !== 'string' || topic.length > MAX_TOPIC_LENGTH || !TOPIC.test(topic) || topic.endsWith('/') || topic.includes('//')) {
    throw new TypeError(
      `[takx-reactive] invalid host event topic ${JSON.stringify(topic)}: expected '<plugin id>/<name>' ` +
        `(ASCII letters, digits and . _ - : /, at most ${MAX_TOPIC_LENGTH} characters), e.g. 'my-plugin/target-picked'.`,
    );
  }
}

/** The topic's namespace (the part before the first `/`). */
export function namespaceOf(topic: string): string {
  return topic.slice(0, topic.indexOf('/'));
}

/**
 * The payload's JSON text. `undefined` is sent as `null`. Throws a `TypeError` for a value JSON can't carry (a
 * function, a symbol, a BigInt, a cycle) and a `RangeError` over `MAX_PAYLOAD_BYTES`.
 */
export function encodePayload(payload: unknown): string {
  const json = payload === undefined ? 'null' : JSON.stringify(payload);
  if (json === undefined) {
    throw new TypeError(`[takx-reactive] host event payload must be JSON-serialisable (got ${typeof payload}).`);
  }
  const bytes = utf8Length(json);
  if (bytes > MAX_PAYLOAD_BYTES) {
    throw new RangeError(
      `[takx-reactive] host event payload is ${bytes} bytes of JSON; the limit is ${MAX_PAYLOAD_BYTES}. ` +
        `Send a reference (a uid, a preference key) instead of the data.`,
    );
  }
  return json;
}

export function utf8Length(s: string): number {
  return new TextEncoder().encode(s).length;
}
