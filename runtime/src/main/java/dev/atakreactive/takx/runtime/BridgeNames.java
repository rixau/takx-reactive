package dev.atakreactive.takx.runtime;

import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The custom bridges of one panel: explicit JS names, checked when they are registered (docs/decisions/
 * 10-custom-bridge-names.md). atak-reactive derived the name from the class name, so minification renamed bridges
 * in release builds, two classes with the same simple name silently overwrote each other, and a bridge that came out
 * as {@code _atak} blanked the app (rixau/atak-reactive#81). Here the plugin names every bridge itself, and:
 * <ul>
 *   <li>the name is an ASCII JS identifier, at most 64 characters, and not a JS reserved word;</li>
 *   <li>it is not a runtime-owned global ({@link #RUNTIME_GLOBALS}) or in the runtime's namespaces
 *   ({@code _takx*}, {@code __takx*}, {@code __atak*});</li>
 *   <li>it isn't an {@code Object.prototype} member ({@code __proto__}, {@code constructor}, {@code toString},
 *   ...);</li>
 *   <li>it doesn't shadow a browser global the page depends on ({@code window}, {@code location}, {@code fetch},
 *   ...);</li>
 *   <li>it isn't already registered on the same panel: a second registration throws, nothing is replaced.</li>
 * </ul>
 * Each {@link ReactivePanel} has its own instance, so the same name on two panels is two separate objects.
 * Not thread-safe: used by the panel's builder on one thread, then frozen with {@link #snapshot()}.
 */
final class BridgeNames
{
    /** Globals the runtime itself puts into or reads from every page. */
    static final Set<String> RUNTIME_GLOBALS = Set.of(
            BridgeInjector.BRIDGE_GLOBAL,   // _takx, the core bridge
            BridgeInjector.PANEL_GLOBAL,    // _takxPanel (#8)
            BridgeInjector.EVENT_GLOBAL,    // __atakBridge, the event global (#9)
            "_atak");                       // atak-reactive's core bridge; the SDK port may look for it

    /** Prefixes reserved for globals the runtime may add later. */
    static final Set<String> RUNTIME_PREFIXES = Set.of("_takx", "__takx", "__atak");

    /** JS reserved words and literals: not usable as {@code window.<name>} in plain code. */
    private static final Set<String> JS_RESERVED = Set.of(
            "break", "case", "catch", "class", "const", "continue", "debugger", "default", "delete", "do", "else",
            "enum", "export", "extends", "false", "finally", "for", "function", "if", "implements", "import", "in",
            "instanceof", "interface", "let", "new", "null", "package", "private", "protected", "public", "return",
            "static", "super", "switch", "this", "throw", "true", "try", "typeof", "var", "void", "while", "with",
            "yield", "await", "async", "arguments", "eval", "undefined", "NaN", "Infinity");

    /**
     * {@code Object.prototype}'s members, which {@code window} inherits. {@code __proto__} can't be set at all
     * ({@code window}'s prototype is immutable: setMember throws), and shadowing the others breaks code that calls
     * them on {@code window}.
     */
    private static final Set<String> OBJECT_PROTOTYPE = Set.of(
            "__proto__", "constructor", "hasOwnProperty", "isPrototypeOf", "propertyIsEnumerable", "toString",
            "toLocaleString", "valueOf", "__defineGetter__", "__defineSetter__", "__lookupGetter__",
            "__lookupSetter__");

    /** Browser globals a page (or React, or the SDK) relies on. Shadowing one breaks the page. */
    private static final Set<String> BROWSER_GLOBALS = Set.of(
            "window", "self", "top", "parent", "frames", "opener", "globalThis", "document", "location", "history",
            "navigator", "screen", "origin", "name", "status", "closed", "length", "event", "external",
            "console", "localStorage", "sessionStorage", "indexedDB", "caches", "crypto", "performance",
            "fetch", "XMLHttpRequest", "WebSocket", "EventSource", "Worker", "URL", "URLSearchParams", "Blob", "File",
            "FormData", "Headers", "Request", "Response", "AbortController", "TextEncoder", "TextDecoder",
            "Event", "CustomEvent", "EventTarget", "Node", "Element", "HTMLElement", "MutationObserver",
            "ResizeObserver", "IntersectionObserver", "DOMParser",
            "JSON", "Math", "Object", "Array", "Function", "String", "Number", "Boolean", "Symbol", "BigInt",
            "Promise", "Proxy", "Reflect", "Date", "RegExp", "Error", "TypeError", "Map", "Set", "WeakMap",
            "WeakSet", "WeakRef", "ArrayBuffer", "DataView", "Uint8Array", "Intl",
            "setTimeout", "setInterval", "clearTimeout", "clearInterval", "requestAnimationFrame",
            "cancelAnimationFrame", "queueMicrotask", "structuredClone", "atob", "btoa",
            "addEventListener", "removeEventListener", "dispatchEvent", "getComputedStyle", "matchMedia",
            "alert", "confirm", "prompt", "open", "close", "print", "focus", "blur", "postMessage", "scroll",
            "scrollTo", "scrollBy");

    /** An ASCII JS identifier (JS allows more; this is the portable subset). */
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]{0,63}");

    private final Map<String, Object> bridges = new LinkedHashMap<>();

    /**
     * Registers {@code bridge} as {@code window.<name>}.
     *
     * @throws IllegalArgumentException the name is invalid or reserved, the name is already registered on this panel,
     *                                  or the object's class is not public (WebKit can't call its methods)
     * @throws NullPointerException     name or bridge is null
     */
    void add(String name, Object bridge)
    {
        Objects.requireNonNull(name, "bridge name");
        Objects.requireNonNull(bridge, "bridge object for " + name);
        final String problem = problem(name);
        if (problem != null) throw new IllegalArgumentException("invalid bridge name \"" + name + "\": " + problem);
        if (bridges.containsKey(name))
        {
            throw new IllegalArgumentException("a bridge named \"" + name + "\" is already registered on this panel ("
                    + bridges.get(name).getClass().getName() + "); bridges are never replaced, pick another name");
        }
        final Class<?> c = bridge.getClass();
        if (!Modifier.isPublic(c.getModifiers()) || c.isAnonymousClass() || c.isSynthetic())
        {
            throw new IllegalArgumentException("bridge \"" + name + "\": " + c.getName() + " must be a named public "
                    + "class, or WebKit can't call its methods (anonymous classes and lambdas aren't)");
        }
        bridges.put(name, bridge);
    }

    /** The registered bridges, in registration order, as an unmodifiable copy. */
    Map<String, Object> snapshot()
    {
        return Collections.unmodifiableMap(new LinkedHashMap<>(bridges));
    }

    /** Why {@code name} can't be a custom bridge name, or null if it can. */
    static String problem(String name)
    {
        if (name == null) return "null";
        if (!IDENTIFIER.matcher(name).matches())
        {
            return "must be an ASCII JS identifier ([A-Za-z_$][A-Za-z0-9_$]*, at most 64 characters)";
        }
        if (RUNTIME_GLOBALS.contains(name)) return "reserved: a global the takx-reactive runtime owns";
        for (String prefix : RUNTIME_PREFIXES)
        {
            if (name.startsWith(prefix)) return "reserved: names starting with " + prefix + " belong to the runtime";
        }
        if (JS_RESERVED.contains(name)) return "a JS reserved word";
        if (OBJECT_PROTOTYPE.contains(name)) return "an Object.prototype member every object inherits (window." + name + ")";
        if (BROWSER_GLOBALS.contains(name)) return "would shadow the browser global window." + name;
        return null;
    }
}
