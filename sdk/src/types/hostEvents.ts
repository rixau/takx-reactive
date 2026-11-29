// Host event bus types (#30), the TAKX replacement for atak-reactive's `IntentData`. Everything exported here is
// re-exported from the package root (`export type *` in ../index.ts). docs/decisions/30-host-event-bus.md.

/**
 * One event on the host event bus, as a listener receives it. `from`, `panel` and `self` are stamped by the
 * takx-reactive runtime, never by the publishing page, so a page can't pretend to be another plugin.
 * TAKX-only; replaces `IntentData` (`{ action, extras }`) from `@atak-reactive/sdk`.
 */
export interface HostEvent<T = unknown> {
  /** `<namespace>/<name>`, e.g. `my-plugin/target-picked`. The namespace is the owning plugin's id, or `takx`. */
  topic: string;
  /** The published JSON value (`null` when none was given). */
  payload: T;
  /** Plugin id of the publisher (the owner passed to `ReactivePanel.builder`), or `takx` for the runtime itself. */
  from: string;
  /** Panel name of the publishing page, or `null` when the plugin's Java code published it. */
  panel: string | null;
  /** True when this page published the event itself (events are delivered to the publisher too). */
  self: boolean;
}

/** A host event listener. */
export type HostEventListener<T = unknown> = (event: HostEvent<T>) => void;

/**
 * Why the runtime refused a publish (`HostEventRefusedError.reason`): `topic` invalid topic, `namespace` not this
 * plugin's namespace or another plugin's `inbox/`, `reserved` the host's `takx/` namespace, `payload` not one
 * complete JSON value, `size` over 64 KiB, `rate` over 100 publishes a second for this panel, `bytes` over 1 MiB of
 * payload a second for this panel (both counted as UTF-8 bytes of the canonical, script-safe text that is delivered,
 * where `<`, `>`, U+2028, U+2029 and control characters are 6-byte `\uXXXX` escapes), `unknown` a reason this SDK doesn't know (a newer runtime).
 */
export type HostEventRefusal = 'topic' | 'namespace' | 'reserved' | 'payload' | 'size' | 'rate' | 'bytes' | 'unknown';
