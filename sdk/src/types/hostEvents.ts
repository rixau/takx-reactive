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
