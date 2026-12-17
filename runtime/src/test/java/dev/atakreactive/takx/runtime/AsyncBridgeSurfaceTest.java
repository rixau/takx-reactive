package dev.atakreactive.takx.runtime;

import netscape.javascript.JSObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** #189 without a WebView: which marks make an async method, its timeout, what it refuses, and its page function. */
class AsyncBridgeSurfaceTest
{
    public static class Mixed
    {
        @BridgeMethod
        public String now()
        {
            return "sync";
        }

        @BridgeMethod(async = true)
        public String fetch(String path)
        {
            return path;
        }

        @BridgeMethod(async = true, timeoutMillis = 1500)
        public void quick()
        {
        }
    }

    public interface AsyncContract
    {
        @BridgeMethod(async = true)
        String load(String id);
    }

    /** Implements an async contract without repeating the mark: still async. */
    public static class Implementing implements AsyncContract
    {
        @Override
        public String load(String id)
        {
            return id;
        }
    }

    /** Repeats the mark but forgets async: refused, never silently synchronous. */
    public static class Conflicting implements AsyncContract
    {
        @BridgeMethod
        @Override
        public String load(String id)
        {
            return id;
        }
    }

    public static class TimeoutOnSync
    {
        @BridgeMethod(timeoutMillis = 10)
        public String a()
        {
            return "a";
        }
    }

    public static class TimeoutTooLong
    {
        @BridgeMethod(async = true, timeoutMillis = BridgeMethod.MAX_TIMEOUT_MILLIS + 1)
        public String a()
        {
            return "a";
        }
    }

    public static class NegativeTimeout
    {
        @BridgeMethod(async = true, timeoutMillis = -1)
        public String a()
        {
            return "a";
        }
    }

    public static class TakesJsObject
    {
        @BridgeMethod(async = true)
        public String a(JSObject o)
        {
            return "a";
        }
    }

    public static class ReturnsJsObject
    {
        @BridgeMethod(async = true)
        public JSObject a()
        {
            return null;
        }
    }

    @Test
    void asyncIsAnAttributeOfTheMarkWithADefaultTimeout()
    {
        final BridgeSurface s = BridgeSurface.of(Mixed.class);
        assertFalse(s.method("now").async());
        assertEquals(0, s.method("now").timeoutMillis());
        assertTrue(s.method("fetch").async());
        assertEquals(BridgeMethod.DEFAULT_TIMEOUT_MILLIS, s.method("fetch").timeoutMillis());
        assertEquals(30_000, BridgeMethod.DEFAULT_TIMEOUT_MILLIS);
        assertTrue(s.method("quick").async());
        assertEquals(1500, s.method("quick").timeoutMillis());
        assertTrue(s.method("quick").returnsVoid());
        assertEquals(java.util.List.of("fetch", "quick"), BridgeMethods.asyncBy(Mixed.class));
        assertEquals(java.util.List.of("fetch", "now", "quick"), BridgeMethods.exposedBy(Mixed.class));
    }

    @Test
    void anInterfacesAsyncMarkCoversItsImplementationAndAConflictingMarkIsRefused()
    {
        assertTrue(BridgeSurface.of(Implementing.class).method("load").async());
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> BridgeSurface.of(Conflicting.class));
        assertTrue(e.getMessage().contains("load is marked") && e.getMessage().contains("async")
                && e.getMessage().contains("sync"), e.getMessage());
    }

    @Test
    void badTimeoutsAndJsObjectsAreRefusedWithTheReason()
    {
        assertTrue(refusal(TimeoutOnSync.class).contains("isn't async"), refusal(TimeoutOnSync.class));
        assertTrue(refusal(TimeoutTooLong.class).contains("timeoutMillis 600001"), refusal(TimeoutTooLong.class));
        assertTrue(refusal(NegativeTimeout.class).contains("timeoutMillis -1"), refusal(NegativeTimeout.class));
        assertTrue(refusal(TakesJsObject.class).contains("takes a JSObject"), refusal(TakesJsObject.class));
        assertTrue(refusal(ReturnsJsObject.class).contains("returns a JSObject"), refusal(ReturnsJsObject.class));
    }

    private static String refusal(Class<?> type)
    {
        return assertThrows(IllegalArgumentException.class, () -> BridgeSurface.of(type)).getMessage();
    }

    @Test
    void anAsyncFunctionReturnsThePagesPromiseAndRejectsThroughItsOwnR()
    {
        final String script = BridgeSurface.of(Mixed.class).script();
                // fetch: makes the promise, keeps its settle functions in the call's own r, dispatches, returns the promise.
        // Pending calls are numbered (r.k) in a list rooted in the page object's closure, with a listener for the
        // runtime's result event, filtered by the bridge's tag g (go's second argument).
        assertTrue(script.startsWith("(function(){'use strict';var S=String,N=Number,E=Error,F=Object.freeze,P=Promise;"
                + "return{go:function(d,g){var o={};var h={n:undefined},c=0,u=function(r){"), script);
        assertTrue(script.contains("window.addEventListener(\"takx:__takxAsyncResult\",function(ev){var x=ev.detail;"
                + "if(!x||x.g!==g)return;for(var r=h.n;r!==undefined;r=r.n){if(r.k===x.k){if(x.ok===true)r.s(x.v);"
                + "else r.j(S(x.v));return;}}});"), script);
        assertTrue(script.contains("o[\"fetch\"]=function(a0){var r={e:undefined,s:undefined,j:undefined,n:undefined,v:undefined,k:++c};"
                + "var p=new P(function(s,j){r.s=function(x){u(r);s(x);};r.j=function(m){u(r);j(new E(m));};});"
                + "if(arguments.length!==1){r.j(\"fetch takes 1 argument\");return p;}"
                + "r.n=h.n;r.v=h;if(h.n!==undefined)h.n.v=r;h.n=r;"
                + "d.dispatch(\"fetch\",[a0===null?null:S(a0)],',',r);if(r.e!==undefined)r.j(r.e);return p;};"), script);
        // A bridge without async methods gets the 0.1-shaped script, with no list.
        assertFalse(BridgeSurface.of(TestBridge.class).script().contains("var h="));
        // now: unchanged synchronous function.
        assertTrue(script.contains("o[\"now\"]=function(){if(arguments.length!==0)return;var r={e:undefined};"
                + "var v=d.dispatch(\"now\",[],',',r);if(r.e!==undefined)throw new E(r.e);return v;};"), script);
    }

    @Test
    void theResultScriptCarriesOnlyJsLiterals()
    {
        assertEquals("window.dispatchEvent(new CustomEvent(\"takx:__takxAsyncResult\",{detail:{g:\"_api\",k:3,ok:true,v:"
                + Js.string("a\"b</script>") + "}}))", BridgeSurface.resultScript("_api", 3, true, false, "a\"b</script>"));
        assertTrue(BridgeSurface.resultScript("x", 1, true, true, null).endsWith("k:1,ok:true}}))"), "void: no v");
        assertTrue(BridgeSurface.resultScript("x", 1, true, false, null).endsWith(",v:null}}))"));
        assertTrue(BridgeSurface.resultScript("x", 1, true, false, 42).endsWith(",v:42}}))"));
        assertTrue(BridgeSurface.resultScript("x", 1, true, false, 2.5).endsWith(",v:(2.5)}}))"));
        assertTrue(BridgeSurface.resultScript("x", 1, true, false, -1e300).endsWith(",v:(-1.0E300)}}))"));
        assertTrue(BridgeSurface.resultScript("x", 1, true, false, Double.NaN).endsWith(",v:NaN}}))"));
        assertTrue(BridgeSurface.resultScript("x", 1, false, false, "boom").endsWith(",ok:false,v:\"boom\"}}))"));
        assertThrows(IllegalStateException.class, () -> BridgeSurface.resultScript("x", 1, true, false, new Object()));
    }

    @Test
    void aRefusalCarriesOnlyItsMessage()
    {
        assertEquals("x.y: the panel is destroyed", String.valueOf(new AsyncCalls.Refused("x.y: the panel is destroyed")));
    }

    @Test
    void theExecutorIsPerPluginNamedDaemonBoundedAndEndsWithItsLastLease() throws Exception
    {
        final BridgeExecutors.Lease a = BridgeExecutors.acquire("exec-test");
        final BridgeExecutors.Lease b = BridgeExecutors.acquire("exec-test");
        final BridgeExecutors.Lease other = BridgeExecutors.acquire("exec-other");
        try
        {
            assertTrue(a.executor() == b.executor(), "one executor per plugin");
            assertFalse(a.executor() == other.executor(), "another plugin has its own");
            final java.util.concurrent.ThreadPoolExecutor x = (java.util.concurrent.ThreadPoolExecutor) a.executor();
            assertEquals(BridgeMethod.ASYNC_THREADS, x.getMaximumPoolSize());
            assertEquals(BridgeExecutors.QUEUE, x.getQueue().remainingCapacity());
            final String[] seen = new String[2];
            a.executor().submit(() -> {
                seen[0] = Thread.currentThread().getName();
                seen[1] = String.valueOf(Thread.currentThread().isDaemon());
            }).get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals("takx-reactive-exec-test-bridge-1", seen[0]);
            assertEquals("true", seen[1]);
            a.close();
            a.close(); // idempotent: doesn't drop b's hold
            assertTrue(BridgeExecutors.running("exec-test"));
            b.close();
            assertFalse(BridgeExecutors.running("exec-test"));
            assertTrue(x.isShutdown());
            assertTrue(x.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(BridgeExecutors.running("exec-other"));
        } finally
        {
            a.close();
            b.close();
            other.close();
        }
    }
}
