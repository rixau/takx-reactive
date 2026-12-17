package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.runtime.inherited.InheritedBridge;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #187 in a real WebView, against a hostile page ({@code secweb/sec.js}) that hooks everything the runtime's injection
 * or a bridge call could hand it a value through, before the runtime injects: {@code Object.prototype} accessors
 * named like the dispatcher's members, {@code Array.prototype} index setters, {@code Function.prototype.call/apply},
 * {@code Object.freeze}, and accessors on {@code window._takx}, {@code _takxPanel} and the custom bridge's name. The
 * page may reach only the marked methods; no Java object reaches it, and no unmarked Java method runs. Needs a display.
 */
class BridgeSecurityFxTest
{
    private static final Duration LOAD = Duration.ofSeconds(30);

    @Test
    void thePageReachesOnlyMarkedMethodsAndNoJavaObject() throws Exception
    {
        final TestBridge core = new TestBridge();
        final SecurityBridge sec = new SecurityBridge();
        final InheritedBridge inh = new InheritedBridge();
        final List<String> calls = new CopyOnWriteArrayList<>();
        final java.io.PrintStream err = System.err;
        final java.io.ByteArrayOutputStream log = new java.io.ByteArrayOutputStream();
        System.setErr(new java.io.PrintStream(new java.io.OutputStream()
        {
            @Override
            public void write(int b)
            {
                log.write(b);
                err.write(b);
            }
        }, true));
        final ReactivePanel p;
        try
        {
            p = onEdt(() -> ReactivePanel.builder("sec-test", BridgeSecurityFxTest.class)
                    .webRoot("secweb").bridge(core).addBridge("sec", sec).addBridge("inh", inh)
                    .build());
        } catch (Exception e)
        {
            System.setErr(err);
            throw e;
        }
        // The single entry point (#187, for #189/#190): every page call passes here with its bridge and method name.
        p.setBridgeInterceptor((d, method, call) -> {
            final long t0 = System.nanoTime();
            try
            {
                return call.run();
            } finally
            {
                calls.add(d.owner() + "/" + d.name() + "." + method + (System.nanoTime() - t0 >= 0 ? "" : "?"));
            }
        });
        try
        {
            await(() -> core.events.stream().anyMatch(e -> e.startsWith("sec ")));
            System.setErr(err);
            // Once per panel, at the first injection (#151's first suggestion): every bridge and its methods.
            final String logged = log.toString();
            assertTrue(logged.contains("sec-test: the page can call window._takx [eventReceived, ready]; "
                    + "window.sec [bigNumber, boom, fromDefault, fromInterface, fromSuper, javaObject, ok, overridden, "
                    + "twelve]"),
                    logged);
            final String json = core.events.stream().filter(e -> e.startsWith("sec ")).findFirst().orElseThrow()
                    .substring("sec ".length());
            @SuppressWarnings("unchecked")
            final Map<String, Object> r = (Map<String, Object>) Json.parse(json);
            assertEquals("", r.get("leaks"), "a Java object reached page code: " + json);
            assertEquals("", r.get("reachable"), json);
            assertEquals(List.of("bigNumber", "boom", "fromDefault", "fromInterface", "fromSuper", "javaObject", "ok",
                    "overridden", "twelve"), r.get("secNames"));
            assertEquals(List.of("eventReceived", "ready"), r.get("takxNames"));
            assertEquals(List.of("isVisible"), r.get("panelNames"));
            // #235: marked methods inherited through javac's synthetic copies are the page's; nothing else is.
            assertEquals(List.of("echo", "hi", "overridden", "own"), r.get("inhNames"));
            assertEquals(true, r.get("frozen"));
            assertEquals(true, r.get("protoIsObject"));
            assertEquals(true, r.get("toStringIsJs"));
            assertEquals("[object Object]", r.get("kind"));
            assertEquals("undefined", r.get("secretAfterWrite"));
            // 0.1 threw the live Java exception into the page (getStackTrace(), getClass(), ...): now a JS Error.
            assertTrue(String.valueOf(r.get("errorKind")).startsWith("object,true,undefined,undefined,[object Error],"),
                    "a bridge exception is not a plain JS Error: " + r.get("errorKind"));
            @SuppressWarnings("unchecked")
            final Map<String, Object> c = (Map<String, Object>) r.get("calls");
            assertEquals("string:ok:x", c.get("ok"));
            assertEquals("string:default", c.get("fromDefault"));
            assertEquals("string:interface", c.get("fromInterface"), "a mark on the interface covers the implementation");
            assertEquals("string:super", c.get("fromSuper"));
            assertEquals("string:sub", c.get("overridden"), "an unmarked override of a marked method stays callable");
            assertTrue(String.valueOf(c.get("javaObject")).startsWith("throws:") && String.valueOf(c.get("javaObject"))
                    .contains("java.util.ArrayList") && c.get("javaObject").toString().contains("#187"), json);
            assertTrue(String.valueOf(c.get("bigNumber")).startsWith("throws:") && c.get("bigNumber").toString()
                    .contains("java.math.BigDecimal"), json);
            assertEquals("throws:java.lang.IllegalStateException: boom from java", c.get("boom"));
            assertEquals("string:ok:y", c.get("viaApply"));
            // Review of #223: undefined flags are exact indices, so index 11 never flags index 1 (nor 1 flag 11).
            assertEquals("string:Integer:0,Integer:1,Integer:2,Integer:3,Integer:4,Integer:5,Integer:6,Integer:7,"
                    + "Integer:8,Integer:9,Integer:10,String:undefined", c.get("twelve"));
            assertEquals("string:String:undefined,Integer:1,Integer:2,Integer:3,Integer:4,Integer:5,Integer:6,"
                    + "Integer:7,Integer:8,Integer:9,Integer:10,Integer:11", c.get("twelveFirst"));
            assertEquals("string:ok:z", c.get("viaCall"));
            assertTrue(String.valueOf(c.get("visible")).startsWith("boolean:"), json);
            assertEquals(0, sec.forbidden.get(), "an unmarked method of the bridge ran");
            assertEquals("string:hi from InheritedBridge", c.get("inhHi"));
            assertEquals("string:echo:e", c.get("inhEcho"));
            assertEquals("string:sub", c.get("inhOverridden"));
            assertEquals("string:own", c.get("inhOwn"));
            assertEquals(2, inh.calls.get(), "the real inherited methods ran once each");
            assertEquals(0, inh.forbidden.get(), "an unmarked method of the inherited bridge ran");
            assertTrue(calls.contains("sec-test/inh.hi"), calls.toString());
            assertTrue(calls.contains("sec-test/sec.ok"), calls.toString());
            assertTrue(calls.contains("sec-test/_takx.eventReceived"), calls.toString());
            assertTrue(calls.contains("sec-test/_takxPanel.isVisible"), calls.toString());
        } finally
        {
            System.setErr(err);
            onEdt(() -> {
                p.destroy();
                return null;
            });
        }
    }

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(60, TimeUnit.SECONDS);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException
    {
        final long deadline = System.nanoTime() + LOAD.toNanos();
        while (!condition.getAsBoolean())
        {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for the page's report");
            Thread.sleep(20);
        }
    }
}
