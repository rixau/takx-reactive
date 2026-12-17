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
 * Marked methods run on the JavaFX thread, as before.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface BridgeMethod
{
}
