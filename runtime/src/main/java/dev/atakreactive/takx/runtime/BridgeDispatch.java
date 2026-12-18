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
 * method and the call's duration ({@link Interceptor}), for async methods (#189) and the slow-call watchdog (#190):
 * every synchronous call is timed by {@link SlowCallWatchdog}.
 * <p>
 * An async method ({@link BridgeMethod#async()}, #189): {@code dispatch} converts the arguments on the JavaFX thread,
 * hands the call to the panel's {@link AsyncCalls} and returns at once; the {@link Interceptor} then runs on the
 * plugin's bridge thread, around the method alone, exactly as it runs on the JavaFX thread for a synchronous call.
 */
public final class BridgeDispatch
{
    /**
     * Runs one page call; the default just runs it. Package-private: the runtime's own hook (#189, #190, tests). Called
     * on the thread the method runs on: the JavaFX thread for a synchronous method, the plugin's bridge thread for an
     * async one ({@link #isAsync}); {@code call.run()} is the method itself, its duration the method's.
     */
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
    /** Where async calls go (#189): the panel's; null outside a panel, where an async call rejects. */
    private volatile AsyncCalls async;
    /** Times every synchronous call (#190): the runtime's one watchdog, or a test's. */
    private volatile SlowCallWatchdog watchdog = SlowCallWatchdog.shared();

    BridgeDispatch(String owner, String name, Object target)
    {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.name = Objects.requireNonNull(name, "name");
        this.target = Objects.requireNonNull(target, "target");
        this.surface = BridgeSurface.of(target.getClass());
        watchdog.ensureStarted();
    }

    /**
     * Called by the page's function for {@code method} (JavaFX thread): converts the arguments, calls the bridge
     * method and returns its result for the page. Never throws into the page: an exception (the method's own, a
     * refused argument or result) is written as its {@code toString()} into {@code error}'s {@code e} and the page's
     * function throws a JS {@code Error} with that message, so the page sees the text 0.1 showed but never the
     * Java exception object.
     * <p>
     * For an async method (#189), {@code error} is the call's {@code r} with the promise's settle functions: after
     * the arguments are converted here, the call is handed to {@link AsyncCalls} and this returns null at once. A
     * call refused here (bad argument, too many pending, no panel) writes {@code e} and the page rejects at once.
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
            if (e.async())
            {
                for (Object v : a)
                {
                    if (v instanceof JSObject) throw new AsyncCalls.Refused(name + "." + method + " is async and can't "
                            + "take a JS object (only the JavaFX thread may use one); pass JSON text");
                }
                final AsyncCalls calls = async;
                if (calls == null) throw new AsyncCalls.Refused(name + "." + method + " is async, and this bridge "
                        + "isn't in a panel");
                calls.start(this, e, () -> interceptor.call(this, method, () -> invoke(e, a)), error);
                return null;
            }
            // #190: a synchronous call holds the JavaFX thread every panel shares; the watchdog times it (and reports
            // it while it runs if it hangs). Names and durations only, never the arguments.
            final SlowCallWatchdog w = watchdog;
            if (w == null) return interceptor.call(this, method, () -> invoke(e, a)); // tests: untimed
            final SlowCallWatchdog.Frame f = w.enter(this, method);
            try
            {
                return interceptor.call(this, method, () -> invoke(e, a));
            } finally
            {
                w.exit(f);
            }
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

    /** The bridge method itself, its result converted for the page; its own exception thrown as is. */
    private Object invoke(BridgeSurface.Exposed e, Object[] a) throws Throwable
    {
        try
        {
            return BridgeSurface.result(e, e.method().invoke(target, a));
        } catch (InvocationTargetException ex)
        {
            throw ex.getCause() == null ? ex : ex.getCause();
        }
    }

    /** True if {@code method} is an async method of the bridge (#189). */
    boolean isAsync(String method)
    {
        final BridgeSurface.Exposed e = surface.method(method);
        return e != null && e.async();
    }

    void setAsync(AsyncCalls calls)
    {
        this.async = calls;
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

    /** Tests (#190): a watchdog with its own thresholds and sink instead of the runtime's; null: untimed (a baseline). */
    void setWatchdog(SlowCallWatchdog w)
    {
        this.watchdog = w;
        if (w != null) w.ensureStarted();
    }

    /** Not the bridge's toString: nothing of the bridge leaks through the dispatcher. */
    @Override
    public String toString()
    {
        return "BridgeDispatch";
    }
}
