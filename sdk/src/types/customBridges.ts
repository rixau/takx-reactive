/**
 * A custom bridge's async method (#189): a Java method marked `@BridgeMethod(async = true)`. The runtime runs it off
 * the JavaFX thread, on the plugin's bridge threads, and the page's function returns a Promise at once: it resolves
 * with the method's result (strings, numbers, booleans and null, as for a synchronous call; structure is JSON text;
 * `void` gives `undefined`) or rejects with an `Error` whose message is the Java exception's text, or a timeout.
 *
 * ```ts
 * declare global {
 *   interface Window {
 *     _store?: { listPlugins: AsyncBridgeMethod<[query: string]>; install: AsyncBridgeMethod<[id: string], void> };
 *   }
 * }
 * const plugins = JSON.parse(await window._store!.listPlugins('maps'));
 * ```
 */
export type AsyncBridgeMethod<Args extends unknown[] = [], Result = string> = (...args: Args) => Promise<Result>;
