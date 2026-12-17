package dev.atakreactive.takx.runtime;

import netscape.javascript.JSObject;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The page-callable surface of a bridge class (#187): its {@link BridgeMethod} methods, how each argument is converted
 * and the script that builds the page's object. Immutable; one per class ({@link #of}).
 * <p>
 * <b>Mechanism.</b> The page never gets the bridge object. For each bridge the runtime makes one
 * {@link BridgeDispatch} (a Java object whose only public method is {@code dispatch}) and, on every injection, runs
 * {@link #script()} in the page: it returns a holder whose own {@code go} function takes the dispatcher as an argument
 * and returns a frozen plain JS object with one function per exposed method. The dispatcher lives only in that
 * function's closure; it is passed with {@code JSObject.call} on the holder's own property, so no page-replaceable
 * function ({@code Function.prototype.call}, a setter on {@code window}, ...) ever sees it. Each function checks the
 * argument count, normalises the arguments in JS (see {@link Param}) and calls {@code dispatch(name, args, undef)}.
 * <p>
 * <b>Conversion</b> reproduces what 0.1's direct exposure did (WebKit calling the object itself; recorded in
 * {@code ConversionFxTest}'s golden file): a call with the wrong number of arguments returns {@code undefined} without
 * calling Java; {@code String} gets JS {@code String(v)} ({@code null} stays null); numeric and boolean primitives get
 * JS {@code Number(v)}, then WebKit's C conversion (x86 truncation: NaN and out-of-range give the type's minimum; a
 * boolean is the low byte of the int); references get the value WebKit would give an {@code Object} parameter if it is
 * an instance of the parameter type, else null ({@code Double} also takes an integer), and {@code undefined} throws
 * "argument type mismatch" except for {@code Object}, which gets the string "undefined".
 */
final class BridgeSurface
{
    /** How the page's script normalises one argument before the dispatcher sees it. */
    enum Param
    {
        /** {@code String}: {@code v === null ? null : String(v)}. */
        STRING,
        /** A numeric or boolean primitive: {@code Number(v)}. */
        NUMBER,
        /** {@code char}: a string as is (its first character), anything else {@code Number(v)}. */
        CHAR,
        /** Any other reference: the value itself; {@code undefined} is flagged. */
        REFERENCE
    }

    /** One exposed method. */
    record Exposed(String name, Method method, Class<?>[] types, Param[] params, boolean returnsVoid)
    {
    }

    private static final Set<Class<?>> REFERENCE_PARAMS = Set.of(Object.class, Number.class, JSObject.class,
            Integer.class, Long.class, Short.class, Byte.class, Double.class, Float.class, Boolean.class,
            Character.class);
    private static final Set<Class<?>> RETURNS = Set.of(void.class, String.class, Object.class, Number.class,
            JSObject.class, int.class, long.class, short.class, byte.class, double.class, float.class, boolean.class,
            char.class, Integer.class, Long.class, Short.class, Byte.class, Double.class, Float.class, Boolean.class,
            Character.class);

    private static final ClassValue<Object> CACHE = new ClassValue<>()
    {
        @Override
        protected Object computeValue(Class<?> type)
        {
            try
            {
                return new BridgeSurface(type);
            } catch (IllegalArgumentException e)
            {
                return e; // thrown again, with a fresh stack, by of()
            }
        }
    };

    private final Class<?> type;
    private final Map<String, Exposed> methods; // name -> method, sorted by name
    private final String script;

    /**
     * The surface of {@code type}.
     *
     * @throws IllegalArgumentException a marked method can't be exposed (see {@link BridgeMethod})
     */
    static BridgeSurface of(Class<?> type)
    {
        final Object v = CACHE.get(type);
        if (v instanceof IllegalArgumentException e) throw new IllegalArgumentException(e.getMessage());
        return (BridgeSurface) v;
    }

    private BridgeSurface(Class<?> type)
    {
        this.type = type;
        final Map<String, Exposed> found = new java.util.TreeMap<>();
        refuseHiddenMarks(type);
        for (Method listed : type.getMethods())
        {
            // Not javac's bridge methods for a covariant or generic override: the real method is listed too. A
            // visibility bridge (#235) stands for a method of a non-public superclass, which is listed instead.
            final Method m = listed.isBridge() || listed.isSynthetic() ? hiddenDeclaration(listed) : listed;
            if (m == null || Modifier.isStatic(m.getModifiers()) || !marked(type, m)) continue;
            final String name = m.getName();
            if (found.containsKey(name))
            {
                throw new IllegalArgumentException(type.getName() + ": @BridgeMethod " + name + " is overloaded; a "
                        + "page method has one signature, give the overloads different names");
            }
            if (name.equals("__proto__")) throw new IllegalArgumentException(type.getName() + ": a page method can't be named __proto__");
            final Class<?>[] types = m.getParameterTypes();
            final Param[] params = new Param[types.length];
            for (int i = 0; i < types.length; i++)
            {
                params[i] = param(type, m, types[i]);
            }
            if (!RETURNS.contains(m.getReturnType()))
            {
                throw new IllegalArgumentException(type.getName() + ": @BridgeMethod " + name + " returns "
                        + m.getReturnType().getName() + "; the page never gets a Java object (#187). Return a String "
                        + "(JSON text for structure), a number, a boolean or void");
            }
            boolean accessible;
            try
            {
                accessible = m.trySetAccessible(); // a public method of a non-public class, or in a named module
            } catch (SecurityException e)
            {
                accessible = false;
            }
            if (!accessible)
            {
                throw new IllegalArgumentException(type.getName() + ": @BridgeMethod " + name + " can't be called by "
                        + "the runtime; declare it in a public class or interface of a package the runtime can reach");
            }
            found.put(name, new Exposed(name, m, types, params, m.getReturnType() == void.class));
        }
        this.methods = Collections.unmodifiableMap(new LinkedHashMap<>(found));
        this.script = buildScript();
    }

    private static Param param(Class<?> owner, Method m, Class<?> t)
    {
        if (t == String.class) return Param.STRING;
        if (t == char.class) return Param.CHAR;
        if (t.isPrimitive()) return Param.NUMBER;
        if (REFERENCE_PARAMS.contains(t)) return Param.REFERENCE;
        throw new IllegalArgumentException(owner.getName() + ": @BridgeMethod " + m.getName() + " takes a "
                + t.getName() + "; the page can pass String, the primitives and their boxes, Number, Object and JSObject");
    }

    /**
     * True if {@code m} (a public method of {@code type}) or a method it overrides or implements, in any superclass or
     * interface, is marked.
     */
    static boolean marked(Class<?> type, Method m)
    {
        if (m.isAnnotationPresent(BridgeMethod.class)) return true;
        if (m.getDeclaringClass() == Object.class) return false;
        if (declaredMarked(type, m.getName(), m.getParameterTypes())) return true;
        // A generic override (get(String) implementing a marked get(T)): javac adds a synthetic bridge method with the
        // erased signature, get(Object), which delegates to it. If such a bridge method is marked (on itself or where
        // it is declared), so is the method it delegates to. Reflection doesn't say which one that is, so it must be
        // the only non-bridge method of that name and arity; otherwise the mark is ambiguous and refused.
        for (Method b : type.getMethods())
        {
            if (!b.isBridge() || hiddenDeclaration(b) != null || !b.getName().equals(m.getName())
                    || b.getParameterCount() != m.getParameterCount()) continue;
            if (!b.isAnnotationPresent(BridgeMethod.class) && !declaredMarked(type, b.getName(), b.getParameterTypes())) continue;
            int candidates = 0;
            for (Method c : type.getMethods())
            {
                if ((!c.isBridge() || hiddenDeclaration(c) != null) && !Modifier.isStatic(c.getModifiers())
                        && c.getName().equals(m.getName()) && c.getParameterCount() == m.getParameterCount()) candidates++;
            }
            if (candidates != 1)
            {
                throw new IllegalArgumentException(type.getName() + ": @BridgeMethod " + m.getName() + " is marked on a "
                        + "generic method and " + candidates + " methods of that name and arity could implement it; "
                        + "mark the implementing method itself and give the others different names");
            }
            return true;
        }
        return false;
    }

    /**
     * The method a visibility bridge stands for (#235), or null if {@code m} is not one. A public class extending a
     * non-public one gets from javac a public synthetic bridge copy of each public method it inherits from it, with
     * the same signature, delegating to it with {@code super}; {@code getMethods()} then lists only the copy. The
     * copy is recognised by elimination: a bridge for a generic or covariant override delegates to a method of the
     * same name and arity declared next to it, so a bridge with none beside it, whose exact signature (return type
     * included) a non-public superclass declares as a public, non-synthetic method, is a visibility bridge. Anything
     * else stays a bridge and is never exposed itself.
     */
    static Method hiddenDeclaration(Method m)
    {
        if (!m.isBridge()) return null;
        final Class<?> owner = m.getDeclaringClass();
        for (Method d : owner.getDeclaredMethods())
        {
            if (!d.isBridge() && !d.isSynthetic() && d.getName().equals(m.getName())
                    && d.getParameterCount() == m.getParameterCount()) return null; // a generic or covariant override
        }
        for (Class<?> c = owner.getSuperclass(); c != null && c != Object.class; c = c.getSuperclass())
        {
            for (Method d : c.getDeclaredMethods())
            {
                if (!d.getName().equals(m.getName()) || d.getReturnType() != m.getReturnType()
                        || !Arrays.equals(d.getParameterTypes(), m.getParameterTypes())) continue;
                // The first declaration up the chain is the one super resolves to; only a real, public method of a
                // non-public class is what a visibility bridge copies.
                return !d.isBridge() && !d.isSynthetic() && Modifier.isPublic(d.getModifiers())
                        && !Modifier.isStatic(d.getModifiers()) && !Modifier.isPublic(c.getModifiers()) ? d : null;
            }
        }
        return null;
    }

    /** True if a supertype of {@code type} declares a marked, non-static, non-private {@code name(params)}. */
    private static boolean declaredMarked(Class<?> type, String name, Class<?>[] params)
    {
        for (Class<?> c : supertypes(type))
        {
            try
            {
                final Method d = c.getDeclaredMethod(name, params);
                if (d.isAnnotationPresent(BridgeMethod.class) && !Modifier.isStatic(d.getModifiers())
                        && !Modifier.isPrivate(d.getModifiers())) return true;
            } catch (NoSuchMethodException e)
            {
                // not declared there
            }
        }
        return false;
    }

    /** {@code type}, its superclasses and every interface they implement, each once. */
    private static List<Class<?>> supertypes(Class<?> type)
    {
        final List<Class<?>> out = new ArrayList<>();
        final Set<Class<?>> seen = new HashSet<>();
        final Deque<Class<?>> todo = new ArrayDeque<>();
        todo.add(type);
        while (!todo.isEmpty())
        {
            final Class<?> c = todo.poll();
            if (c == null || c == Object.class || !seen.add(c)) continue;
            out.add(c);
            if (c.getSuperclass() != null) todo.add(c.getSuperclass());
            todo.addAll(Arrays.asList(c.getInterfaces()));
        }
        return out;
    }

    /** A mark the page could never reach is a mistake: say so instead of silently exposing nothing. */
    private static void refuseHiddenMarks(Class<?> type)
    {
        for (Class<?> c : supertypes(type))
        {
            for (Method d : c.getDeclaredMethods())
            {
                if (!d.isAnnotationPresent(BridgeMethod.class)) continue;
                if (Modifier.isStatic(d.getModifiers()))
                {
                    throw new IllegalArgumentException(c.getName() + ": @BridgeMethod " + d.getName() + " is static; "
                            + "only instance methods are page methods");
                }
                if (!Modifier.isPublic(d.getModifiers()))
                {
                    throw new IllegalArgumentException(c.getName() + ": @BridgeMethod " + d.getName() + " is not "
                            + "public; make it public or remove the mark");
                }
            }
        }
    }

    Class<?> type()
    {
        return type;
    }

    /** Exposed method names, sorted. */
    List<String> names()
    {
        return List.copyOf(methods.keySet());
    }

    /** The exposed method called {@code name}, or null. */
    Exposed method(String name)
    {
        return name == null ? null : methods.get(name);
    }

    boolean isEmpty()
    {
        return methods.isEmpty();
    }

    /**
     * The script run in the page on each injection: evaluates to {@code {go: function(d)}}, which returns the page's
     * frozen object for dispatcher {@code d}. It reads only the page's {@code String}, {@code Number}, {@code Error}
     * and {@code Object.freeze} (once, when it runs), which only ever get the page's own arguments, a message string
     * or the page object, never {@code d} or another Java object. A Java exception never crosses: the dispatcher
     * writes its text into the call's own {@code r.e} (an own data property, so no page setter runs) and the function
     * throws a JS {@code Error} with it (0.1 threw the live Java exception object into the page).
     */
    String script()
    {
        return script;
    }

    private String buildScript()
    {
        final StringBuilder b = new StringBuilder(256 + methods.size() * 160);
        b.append("(function(){'use strict';var S=String,N=Number,E=Error,F=Object.freeze;return{go:function(d){var o={};");
        for (Exposed e : methods.values())
        {
            final int n = e.params().length;
            final String name = Js.string(e.name());
            b.append("o[").append(name).append("]=function(");
            for (int i = 0; i < n; i++) b.append(i == 0 ? "" : ",").append('a').append(i);
            b.append("){if(arguments.length!==").append(n).append(")return;var r={e:undefined};");
            b.append("var v=d.dispatch(").append(name).append(",[");
            final StringBuilder undef = new StringBuilder();
            for (int i = 0; i < n; i++)
            {
                final String a = "a" + i;
                if (i > 0) b.append(',');
                switch (e.params()[i])
                {
                    case STRING -> b.append(a).append("===null?null:S(").append(a).append(')');
                    case NUMBER -> b.append("N(").append(a).append(')');
                    case CHAR -> b.append("typeof ").append(a).append("==='string'?").append(a).append(":N(").append(a).append(')');
                    case REFERENCE -> {
                        b.append(a);
                        undef.append("+(").append(a).append("===undefined?'").append(i).append(",':'')");
                    }
                }
            }
            b.append("],','").append(undef).append(",r);if(r.e!==undefined)throw new E(r.e);");
            b.append(e.returnsVoid() ? "return;" : "return v;").append("};");
        }
        b.append("return typeof F==='function'?F(o):o;}};})()");
        return b.toString();
    }

    // --- conversion (JavaFX thread, from BridgeDispatch)

    /**
     * Converts the page's normalised arguments for {@code e}.
     *
     * @param undef indices of REFERENCE arguments that were {@code undefined}: {@code ","} then an {@code "i,"} entry
     *              each, so every index is delimited on both sides ({@code ",1,11,"})
     * @throws IllegalArgumentException "argument type mismatch", as WebKit's direct call threw
     */
    static Object[] arguments(Exposed e, JSObject args, String undef)
    {
        final int n = e.params().length;
        final Object[] out = new Object[n];
        for (int i = 0; i < n; i++)
        {
            final Object v = args.getSlot(i);
            final Class<?> t = e.types()[i];
            out[i] = switch (e.params()[i])
            {
                case STRING -> v == null ? null : v instanceof String s ? s : mismatch();
                case NUMBER -> primitive(t, number(v));
                case CHAR -> v instanceof String s ? (Object) (s.isEmpty() ? '\0' : s.charAt(0))
                        : (Object) (char) int32(number(v));
                case REFERENCE -> undef != null && undef.contains("," + i + ",") ? undefinedFor(t) : reference(t, v);
            };
        }
        return out;
    }

    private static Object mismatch()
    {
        throw new IllegalArgumentException("argument type mismatch");
    }

    private static double number(Object v)
    {
        return v instanceof Number n ? n.doubleValue() : Double.NaN;
    }

    private static Object primitive(Class<?> t, double d)
    {
        if (t == int.class) return int32(d);
        if (t == long.class) return int64(d);
        if (t == double.class) return d;
        if (t == float.class) return (float) d;
        if (t == short.class) return (short) int32(d);
        if (t == byte.class) return (byte) int32(d);
        if (t == boolean.class) return (int32(d) & 0xFF) != 0;
        throw new IllegalStateException("not a numeric primitive: " + t);
    }

    /** C's double to int32 on x86 (cvttsd2si): truncation, and NaN or out of range give the minimum. */
    static int int32(double d)
    {
        return d > -2147483649.0 && d < 2147483648.0 ? (int) d : Integer.MIN_VALUE;
    }

    /** C's double to int64 on x86: truncation, and NaN or out of range give the minimum. */
    static long int64(double d)
    {
        return d >= -9.223372036854775808E18 && d < 9.223372036854775808E18 ? (long) d : Long.MIN_VALUE;
    }

    private static Object undefinedFor(Class<?> t)
    {
        if (t == Object.class) return "undefined";
        return mismatch();
    }

    /** What WebKit gave a reference parameter: the natural value if it is an instance of {@code t}, else null. */
    private static Object reference(Class<?> t, Object v)
    {
        if (v == null) return null;
        if (t == Double.class) return v instanceof Number n && !(v instanceof Float) ? (Object) n.doubleValue() : null;
        if (t == Character.class) return v instanceof String s ? (Object) (s.isEmpty() ? '\0' : s.charAt(0)) : null;
        return t.isInstance(v) ? v : null;
    }

    /**
     * The value handed back to WebKit for the page: never a Java object other than a string, a boxed number or a
     * boolean (or the page's own {@link JSObject}).
     *
     * @throws IllegalStateException the method returned another Java object
     */
    static Object result(Exposed e, Object r)
    {
        if (r == null || r instanceof String || r instanceof Boolean || r instanceof Integer || r instanceof Long
                || r instanceof Double || r instanceof JSObject) return r;
        if (r instanceof Short || r instanceof Byte) return ((Number) r).intValue();
        if (r instanceof Float f) return f.doubleValue();
        if (r instanceof Character c) return String.valueOf(c.charValue());
        throw new IllegalStateException("bridge method " + e.name() + " returned a " + r.getClass().getName()
                + "; the page only gets strings, numbers, booleans and null (#187)");
    }
}
