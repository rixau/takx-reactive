package dev.atakreactive.takx.runtime;

import netscape.javascript.JSObject;

import java.lang.reflect.InvocationTargetException;
import java.util.Objects;

/**
 * The runtime's dispatcher for one bridge of one panel (#187). Not for plugins: only the runtime creates one, and the
 * page's object for the bridge ({@link BridgeSurface#script()}) holds it in a closure the page can't read. It is
 * public only because WebKit calls methods of public classes; its one public method checks the name against the
 * bridge's {@link BridgeMethod} methods, so even a dispatcher that reached the page could call nothing else.
 * <p>
 * Every page call to a bridge passes through {@link #dispatch}: the single place that knows the panel, the bridge, the
 * method and the call's duration ({@link Interceptor}), for async methods (#189) and the slow-call watchdog (#190).
 */
public final class BridgeDispatch
{
    /** Runs one page call; the default just runs it. Package-private: the runtime's own hook (#189, #190, tests). */
    interface Interceptor
    {
        Object call(BridgeDispatch dispatch, String method, Call call) throws Throwable;
    }

    /** The bridge method call itself, with its arguments converted. */
    interface Call
    {
        Object run() throws Throwable;
    }

    static final Interceptor DIRECT = (dispatch, method, call) -> call.run();

    private final String owner;
    private final String name;
    private final Object target; // strong reference: the page only holds this dispatcher weakly (gotcha 5)
    private final BridgeSurface surface;
    private volatile Interceptor interceptor = DIRECT;

    BridgeDispatch(String owner, String name, Object target)
    {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.name = Objects.requireNonNull(name, "name");
        this.target = Objects.requireNonNull(target, "target");
        this.surface = BridgeSurface.of(target.getClass());
    }

    /**
     * Called by the page's function for {@code method} (JavaFX thread): converts the arguments, calls the bridge
     * method and returns its result for the page. Never throws into the page: an exception (the method's own, a
     * refused argument or result) is written as its {@code toString()} into {@code error}'s {@code e} and the page's
     * function throws a JS {@code Error} with that message, so the page sees the text 0.1 showed but never the
     * Java exception object.
     *
     * @param method a {@link BridgeMethod} method of the bridge; any other name fails the call
     * @param args   the page's normalised arguments (a JS array)
     * @param undef  which reference arguments were {@code undefined} ({@code "i,"} entries)
     * @param error  the call's JS object with an own {@code e} property, set to the error text if the call fails
     * @return the result for the page, or null when the call failed
     */
    public Object dispatch(String method, JSObject args, String undef, JSObject error)
    {
        try
        {
            final BridgeSurface.Exposed e = surface.method(method);
            if (e == null || args == null) throw new IllegalArgumentException("no bridge method " + method);
            final Object[] a = BridgeSurface.arguments(e, args, undef);
            return interceptor.call(this, method, () -> {
                try
                {
                    return BridgeSurface.result(e, e.method().invoke(target, a));
                } catch (InvocationTargetException ex)
                {
                    throw ex.getCause() == null ? ex : ex.getCause();
                }
            });
        } catch (Throwable t)
        {
            if (error == null) return null;
            try
            {
                error.setMember("e", String.valueOf(t));
            } catch (RuntimeException ignored)
            {
                // the page is gone
            }
            return null;
        }
    }

    /** The plugin id of the panel. */
    String owner()
    {
        return owner;
    }

    /** The bridge's JS name ({@code _takx}, {@code _takxPanel} or a custom bridge's name). */
    String name()
    {
        return name;
    }

    Object target()
    {
        return target;
    }

    BridgeSurface surface()
    {
        return surface;
    }

    void setInterceptor(Interceptor i)
    {
        this.interceptor = i == null ? DIRECT : i;
    }

    /** Not the bridge's toString: nothing of the bridge leaks through the dispatcher. */
    @Override
    public String toString()
    {
        return "BridgeDispatch";
    }
}
