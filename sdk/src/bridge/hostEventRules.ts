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

/** Publishes a page may make per second, per panel; the rest are refused (`rate`). */
export const MAX_PUBLISHES_PER_SECOND = 100;

/** Payload bytes (UTF-8 JSON) a page may publish per second, per panel; the rest are refused (`bytes`). */
export const MAX_PAYLOAD_BYTES_PER_SECOND = 1024 * 1024;

/** Topics one page may subscribe to at once. */
export const MAX_TOPICS_PER_PANEL = 256;

/** Why the runtime refused a publish: the bridge returns `'refused:<reason>'`. */
export const REFUSAL_REASONS = ['topic', 'namespace', 'reserved', 'payload', 'size', 'rate', 'bytes'] as const;

/** Namespace reserved for events the host (takx-reactive's runtime) publishes. Pages may subscribe, not publish. */
export const HOST_NAMESPACE = 'takx';

/**
 * `<namespace>/<name>`. The namespace uses the runtime's plugin-id grammar exactly (`RuntimeData.validId`:
 * `[a-z0-9._-]{1,64}`, not `.` or `..`), because it is a plugin id (the `ReactivePanel.builder` owner) or `takx`.
 */
const TOPIC = /^([a-z0-9._-]{1,64})\/[A-Za-z0-9][A-Za-z0-9._:/-]*$/;

/** Throws a `TypeError` naming the rule when `topic` isn't a valid host event topic. */
export function checkTopic(topic: unknown): asserts topic is string {
  const m = typeof topic === 'string' ? TOPIC.exec(topic) : null;
  if (
    !m ||
    m[1] === '.' ||
    m[1] === '..' ||
    (topic as string).length > MAX_TOPIC_LENGTH ||
    (topic as string).endsWith('/') ||
    (topic as string).includes('//')
  ) {
    throw new TypeError(
      `[takx-reactive] invalid host event topic ${JSON.stringify(topic)}: expected '<plugin id>/<name>' ` +
        `(plugin id: [a-z0-9._-]{1,64}; name: ASCII letters, digits and . _ - : /, at most ${MAX_TOPIC_LENGTH} characters), e.g. 'my-plugin/target-picked'.`,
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
  // Counted as the runtime counts it: the canonical, script-safe text that is delivered (a '<' is 6 bytes).
  const bytes = Math.max(utf8Length(json), deliveredBytes(json));
  if (bytes > MAX_PAYLOAD_BYTES) {
    throw new RangeError(
      `[takx-reactive] host event payload is ${bytes} bytes of delivered JSON; the limit is ${MAX_PAYLOAD_BYTES}. ` +
        `Send a reference (a uid, a preference key) instead of the data.`,
    );
  }
  return json;
}

export function utf8Length(s: string): number {
  return new TextEncoder().encode(s).length;
}

/**
 * What the size cap and the byte budget count, as the runtime counts it: the UTF-8 bytes of the payload's canonical,
 * script-safe text, the form delivered to every page (runtime `Json.canonical`, BHV-HE-03/06). That is
 * `JSON.stringify` with `<`, `>`, U+2028, U+2029 and every control character other than `\n`, `\r` and `\t`
 * written as `\uXXXX`, so a `<` counts 6 bytes. `json` must be one JSON value.
 */
export function deliveredBytes(json: string): number {
  return utf8Length(canonicalText(JSON.parse(json)));
}

function canonicalText(v: unknown): string {
  if (v === null || typeof v === 'boolean' || typeof v === 'number') return JSON.stringify(v);
  if (typeof v === 'string') return canonicalString(v);
  if (Array.isArray(v)) return `[${v.map(canonicalText).join(',')}]`;
  const o = v as Record<string, unknown>;
  return `{${Object.keys(o)
    .map((k) => `${canonicalString(k)}:${canonicalText(o[k])}`)
    .join(',')}}`;
}

function canonicalString(s: string): string {
  let out = '"';
  for (const ch of s) {
    const c = ch.codePointAt(0)!;
    if (ch === '"') out += '\\"';
    else if (ch === '\\') out += '\\\\';
    else if (ch === '\n') out += '\\n';
    else if (ch === '\r') out += '\\r';
    else if (ch === '\t') out += '\\t';
    else if (c < 0x20 || ch === '<' || ch === '>' || c === 0x2028 || c === 0x2029) out += `\\u${c.toString(16).padStart(4, '0')}`;
    else out += ch;
  }
  return out + '"';
}
