package dev.atakreactive.takx.runtime;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a bridge method the page may call (#187), like Android's {@code @JavascriptInterface}. The runtime never gives
 * the page a bridge object itself: {@code window._takx} and each {@code window.<name>} of
 * {@link ReactivePanel.Builder#addBridge} are plain JS objects with one function per marked method, which call the
 * Java method through the runtime. Nothing else of the object is reachable from the page: no unmarked method, no
 * field, nothing inherited from {@code Object} ({@code getClass()}, {@code wait()}, ...).
 * <ul>
 *   <li>The method must be public and not static. It may be declared on the bridge's class, a superclass (a
 *   package-private one included, #235) or an interface (a default method included); a mark on a method also marks every method that overrides or implements
 *   it, so an interface can declare a page contract and a class implement it without repeating the marks. That holds
 *   for a generic interface too ({@code get(T)} marked covers {@code get(String)}), unless two methods of that name
 *   and arity could implement it: then the bridge is refused.</li>
 *   <li>Names must be unique: two marked methods with the same name (overloads) are refused.</li>
 *   <li>Parameters: {@code String}, the primitives, their boxes, {@code Number}, {@code Object} and
 *   {@code netscape.javascript.JSObject}. Returns: {@code void}, those types, and {@code char}/{@code Character} (sent
 *   as a one-character string). A Java object never reaches the page: a method declared to return anything else is
 *   refused, and an {@code Object} or {@code Number} return that turns out to be another Java object throws in the
 *   page. Pass structure as JSON text.</li>
 *   <li>A bridge with no marked method logs a warning naming it when the panel is built; the page then sees an empty
 *   object. Each panel logs every bridge's exposed methods once, at its first injection.</li>
 * </ul>
 * <b>Threads.</b> A marked method runs on the JavaFX thread, which every panel of every plugin shares, unless it is
 * {@link #async()}: keep a synchronous method short, and never block in it (no network I/O, no waiting on the EDT, no
 * {@code java.awt.Desktop} or {@code Toolkit}, which can take TAKX's global AWT lock).
 * <p>
 * <b>Async methods</b> ({@code @BridgeMethod(async = true)}, #189). The page's function returns a {@code Promise} at
 * once; the runtime converts the arguments on the JavaFX thread (as for a synchronous call) and runs the method on the
 * plugin's bridge executor: named daemon threads {@code takx-reactive-<plugin id>-bridge-N}, at most
 * {@link #ASYNC_THREADS} per plugin, shared by its panels and shut down when its last panel is destroyed. Never on the
 * JavaFX thread or the EDT, so the method may block: network I/O belongs here.
 * <ul>
 *   <li>The promise resolves with the return value, converted as for a synchronous call ({@code void}: {@code
 *   undefined}), or rejects with a JS {@code Error} whose message is the text a synchronous call would throw (the
 *   exception's {@code toString()}). No Java object reaches the page either way.</li>
 *   <li>A call that hasn't returned after {@link #timeoutMillis()} (default {@link #DEFAULT_TIMEOUT_MILLIS}) is
 *   rejected with {@code "<bridge>.<method> timed out after N ms"}, logged with the plugin and the method, and its
 *   thread is interrupted. Its result, if it ever returns, is dropped.</li>
 *   <li>A result reaches only the page that made the call: if the page has navigated away or reloaded, or the panel
 *   was destroyed, it is dropped (and the calls still running are interrupted). While the panel is paused (hidden) it
 *   is queued with the panel's events, in order, and delivered when the panel is shown again (#186).</li>
 *   <li>At most {@link #ASYNC_PENDING_PER_PAGE} calls per page may be pending (running, waiting for a thread, or
 *   waiting for the panel to be shown); a call beyond that rejects at once.</li>
 *   <li>The method may take {@code String}, the primitives, their boxes, {@code Number} and {@code Object}, but not
 *   {@code JSObject}, and may not return one: a JS object can only be used on the JavaFX thread. An {@code Object}
 *   argument that is a JS object rejects the call. Pass structure as JSON text.</li>
 *   <li>To touch JavaFX state from the method, post it with {@link ReactivePanel#runOnFxLater} (it never waits); to
 *   touch Swing or TAKX's model, use {@code SwingUtilities.invokeLater}, or {@code invokeAndWait} with care: the
 *   bridge thread may wait on the EDT, the EDT must never wait on it. The runtime itself hands the result to the
 *   JavaFX thread with {@code Platform.runLater} and never waits for it.</li>
 * </ul>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface BridgeMethod
{
    /** An {@link #async()} method's timeout when {@link #timeoutMillis()} is left at 0: 30 seconds. */
    long DEFAULT_TIMEOUT_MILLIS = 30_000;
    /** The largest {@link #timeoutMillis()}: 10 minutes. */
    long MAX_TIMEOUT_MILLIS = 600_000;
    /** How many threads a plugin's bridge executor runs async calls on, at most. */
    int ASYNC_THREADS = 4;
    /** How many async calls one page may have pending at once; one more rejects at once. */
    int ASYNC_PENDING_PER_PAGE = 64;

    /**
     * Runs the method off the JavaFX thread, on the plugin's bridge executor, and gives the page a {@code Promise} of
     * its result (#189). See the class description.
     */
    boolean async() default false;

    /**
     * An async method's timeout in milliseconds, 1 to {@link #MAX_TIMEOUT_MILLIS}; 0 (the default) means
     * {@link #DEFAULT_TIMEOUT_MILLIS}. Only for an {@link #async()} method: set on a synchronous one, the bridge is
     * refused.
     */
    long timeoutMillis() default 0;
}
