package dev.atakreactive.takx.runtime;

import com.sun.javafx.webkit.Accessor;
import com.sun.webkit.WebPage;
import javafx.application.Platform;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Plugin routes in a real WebView (#227): a route serves what the plugin fetched, so its HTML or SVG must never run as
 * a page with the bridges. src/test/resources/routeweb is the panel's page (custom bridge {@code window.probe}); the
 * route {@code /x/} serves an HTML document and an SVG, each with an inline script, an external script and an image,
 * plus a beacon: a script that ran would request {@code x/beacon/<name>} (and mark {@code parent.__ran}), while the
 * images prove the document itself was loaded. A bundle document with the same external script is the control: its
 * script runs. Needs a display (CI: xvfb-run).
 */
class RouteFxTest
{
    private static final Duration LOAD = Duration.ofSeconds(30);
    /** After a load, how long a script that wasn't blocked would have had to run. */
    private static final long SETTLE_MS = 1500;
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4z8DwHwAFAAH/iZk9HQAAAABJRU5ErkJggg==");

    private static final String HTML = "<!doctype html><html><head><meta charset=\"utf-8\"><title>route doc</title></head>"
            + "<body><p>a route document</p><img src=\"beacon/html-img\">"
            + "<script>try{window.parent.__ran+='html-inline;';}catch(e){} try{window.top.__ran+='top-html-inline;';}"
            + "catch(e){} new Image().src='beacon/html-inline'; document.title='ran';</script>"
            + "<script src=\"../ctl.js\" data-beacon=\"beacon/html-ext\"></script></body></html>";

    private static final String SVG = "<svg xmlns=\"http://www.w3.org/2000/svg\" "
            + "xmlns:xlink=\"http://www.w3.org/1999/xlink\" width=\"10\" height=\"10\" "
            + "onload=\"new Image().src='beacon/svg-onload'\">"
            + "<image xlink:href=\"beacon/svg-img\" width=\"1\" height=\"1\"/>"
            + "<script>try{window.parent.__ran+='svg-inline;';}catch(e){} new Image().src='beacon/svg-inline';</script>"
            + "<rect width=\"10\" height=\"10\" fill=\"red\"/></svg>";

    private final List<String> hits = new CopyOnWriteArrayList<>();
    private final List<String> handlerThreads = new CopyOnWriteArrayList<>();
    private final List<String> console = new CopyOnWriteArrayList<>();

    private RouteResponse serve(RouteRequest req)
    {
        handlerThreads.add(Thread.currentThread().getName() + " fx=" + Platform.isFxApplicationThread() + " edt="
                + SwingUtilities.isEventDispatchThread());
        final String p = req.path();
        if (p.startsWith("beacon/"))
        {
            hits.add(p.substring("beacon/".length()));
            return RouteResponse.ok("image/png", PNG);
        }
        return switch (p)
        {
            case "icon.png" -> RouteResponse.ok("image/png", PNG);
            case "doc.html" -> RouteResponse.ok("text/html; charset=utf-8", HTML.getBytes(StandardCharsets.UTF_8));
            case "doc.svg" -> RouteResponse.ok("image/svg+xml", SVG.getBytes(StandardCharsets.UTF_8));
            // Script text under a non-script type: nosniff keeps the page from running it as a classic script.
            case "text.js" -> RouteResponse.ok("text/plain", "window.__ranPlain = 1;".getBytes(StandardCharsets.UTF_8));
            default -> null;
        };
    }

    @Test
    void routeDocumentsNeverRunScriptOrGetTheBridges() throws Exception
    {
        // The runtime's log (slf4j-simple writes to the current System.err): a route URL's query never reaches it.
        final java.io.PrintStream err = System.err;
        final java.io.ByteArrayOutputStream logged = new java.io.ByteArrayOutputStream();
        System.setErr(new java.io.PrintStream(teeTo(err, logged), true, StandardCharsets.UTF_8));
        try
        {
            run(logged);
        } finally
        {
            System.setErr(err);
        }
    }

    private static java.io.OutputStream teeTo(java.io.OutputStream a, java.io.OutputStream b)
    {
        return new java.io.OutputStream()
        {
            @Override
            public void write(int c) throws java.io.IOException
            {
                a.write(c);
                synchronized (b)
                {
                    b.write(c);
                }
            }

            @Override
            public void write(byte[] buf, int off, int len) throws java.io.IOException
            {
                a.write(buf, off, len);
                synchronized (b)
                {
                    b.write(buf, off, len);
                }
            }
        };
    }

    private static String logged(java.io.ByteArrayOutputStream b)
    {
        synchronized (b)
        {
            return b.toString(StandardCharsets.UTF_8);
        }
    }

    private void run(java.io.ByteArrayOutputStream logged) throws Exception
    {
        final TestBridge probe = new TestBridge();
        final ReactivePanel p = onEdt(() -> ReactivePanel.builder("routes-fx", RouteFxTest.class).webRoot("routeweb")
                .addBridge("probe", probe).addRoute("/x/", this::serve)
                .consoleSink((o, panel, m, s, l) -> console.add(m)).build());
        try
        {
            await("takxready", () -> !probe.ready.isEmpty());
            assertEquals(1, p.injections());
            final String index = p.pageUrl();

            // The use case: an image the plugin serves loads in the page, under the page's unchanged policy.
            page(p, "(function(){var i=new Image();i.id='icon';i.src='x/icon.png';document.body.appendChild(i);})()");
            await("the route image", () -> "1".equals(page(p, "String(document.getElementById('icon').naturalWidth)")));

            // Control: a bundle document in a frame runs the same external script; the beacon and parent.__ran work.
            frame(p, "ctl", "ctl.html");
            await("the control frame's script", () -> hits.contains("ctl-script"));
            await("the control's parent mark", () -> page(p, "window.__ran").contains("x/beacon/ctl-script;"));

            // The route's HTML in a frame: loaded (its image arrives), but no script of it runs, and it is opaque.
            frame(p, "fhtml", "x/doc.html");
            await("the route HTML's image", () -> hits.contains("html-img"));
            frame(p, "fsvg", "x/doc.svg");
            await("the route SVG's image", () -> hits.contains("svg-img"));
            Thread.sleep(SETTLE_MS);
            assertNoScriptRan(p);
            assertEquals("null", page(p, "String(document.getElementById('fhtml').contentDocument)"),
                    "the route frame is not sandboxed into an opaque origin");

            // As an <img>, the SVG renders; its script never runs (images never run script).
            page(p, "(function(){var i=new Image();i.id='svgimg';i.src='x/doc.svg';document.body.appendChild(i);})()");
            await("the SVG image", () -> "10".equals(page(p, "String(document.getElementById('svgimg').naturalWidth)")));

            // Script text served as text/plain: the page can't run it as a script (nosniff).
            page(p, "(function(){var s=document.createElement('script');s.src='x/text.js';"
                    + "s.onerror=function(){window.__plainError=1;};document.head.appendChild(s);})()");
            await("the refused script", () -> "1".equals(page(p, "String(window.__plainError)")));
            assertEquals("undefined", page(p, "typeof window.__ranPlain"));

            // The main frame: the navigation lock refuses to make a route the panel's page, by any means.
            final long blocked = p.blockedNavigations();
            final int htmlLoads = count("html-img");
            page(p, "location.href = 'x/doc.html?q=SECRETQ1#SECRETF1'");
            await("the blocked navigation", () -> p.blockedNavigations() > blocked);
            page(p, "(function(){var f=document.createElement('form');f.method='get';f.action='x/doc.html';"
                    + "document.body.appendChild(f);f.submit();})()");
            await("the blocked form", () -> p.blockedNavigations() > blocked + 1);
            page(p, "(function(){var a=document.createElement('a');a.href='x/%64oc.html';a.target='_top';"
                    + "document.body.appendChild(a);a.click();})()");
            await("the blocked encoded link", () -> p.blockedNavigations() > blocked + 2);
            Thread.sleep(SETTLE_MS);
            assertEquals(index, location(p), "the panel's page was replaced");
            assertEquals(1, p.injections());
            assertEquals(htmlLoads, count("html-img"), "the route document was loaded as the page");

            // Defense in depth: without the lock's WebKit hook (a navigation that got through anyway), the route
            // document becomes the main frame, and still gets no bridge and runs no script.
            fx(() -> {
                final WebPage wp = Accessor.getPageFor(PanelFx.webView(p).getEngine());
                final Field f = WebPage.class.getDeclaredField("policyClient");
                f.setAccessible(true);
                f.set(wp, null);
                return null;
            });
            page(p, "location.href = 'x/doc.html?q=SECRETQ2#SECRETF2'");
            await("the route document as the main frame", () -> location(p).contains("/x/doc.html?q=SECRETQ2"));
            Thread.sleep(SETTLE_MS);
            assertEquals(1, p.injections(), "the bridges were injected into the route document");
            assertEquals(1, p.routePagesRefused());
            assertEquals("undefined", page(p, "typeof window.probe"));
            assertEquals("undefined", page(p, "typeof window._takxPanel"));
            assertEquals("undefined", page(p, "typeof window._takx"));
            assertFalse("ran".equals(page(p, "document.title")), "the route document's script ran");
            assertNoScriptRan(p);

            // The log names the blocked and the refused route URL, but never their query or fragment (or the token).
            final String log = logged(logged);
            assertTrue(log.contains("blocked navigate of the panel's page to http://127.0.0.1:"), log);
            assertTrue(log.contains("/x/doc.html?…: a plugin route is never opened"), log);
            assertTrue(log.contains("not injecting the bridge into http://127.0.0.1:"), log);
            assertTrue(log.contains("/x/doc.html?…: a plugin route is never a bridged page"), log);
            for (String secret : List.of("SECRETQ1", "SECRETF1", "SECRETQ2", "SECRETF2"))
            {
                assertFalse(log.contains(secret), secret + " reached the log");
            }
            final String token = index.substring(index.lastIndexOf('/', index.length() - 2) + 1, index.length() - 1);
            assertFalse(log.contains(token), "the session token reached the log");

            // Handlers ran on the route threads only.
            assertFalse(handlerThreads.isEmpty());
            for (String t : handlerThreads)
            {
                assertTrue(t.startsWith("takx-reactive-routes-fx-route-") && t.endsWith(" fx=false edt=false"), t);
            }
            // The route policy is one WebKit fully understands (#180).
            assertEquals(List.of(), console.stream()
                    .filter(l -> l.contains("Unrecognized") || l.contains("unrecognized")).toList(), "console: " + console);
        } finally
        {
            onEdt(() -> {
                p.destroy();
                return null;
            });
        }
    }

    private void assertNoScriptRan(ReactivePanel p)
    {
        for (String h : List.of("html-inline", "html-ext", "svg-inline", "svg-onload"))
        {
            assertFalse(hits.contains(h), "a route document's script ran (" + h + "); hits " + hits);
        }
        final String ran = page(p, "String(window.__ran)");
        assertFalse(ran.contains("html") || ran.contains("svg"), "a route document reached the page: " + ran);
    }

    private int count(String hit)
    {
        return (int) hits.stream().filter(hit::equals).count();
    }

    private static void frame(ReactivePanel p, String id, String src)
    {
        page(p, "(function(){var f=document.createElement('iframe');f.id='" + id + "';f.src='" + src
                + "';document.body.appendChild(f);})()");
    }

    private static String location(ReactivePanel p)
    {
        try
        {
            return fx(() -> PanelFx.webView(p).getEngine().getLocation());
        } catch (Exception e)
        {
            return "";
        }
    }

    /** Evaluates {@code js} in the panel's page on the JavaFX thread; "" before there is a page. */
    private static String page(ReactivePanel p, String js)
    {
        try
        {
            return fx(() -> {
                final javafx.scene.web.WebView v = PanelFx.webView(p);
                return v == null ? "" : String.valueOf(v.getEngine().executeScript(js));
            });
        } catch (Exception e)
        {
            return "";
        }
    }

    private static <T> T fx(Callable<T> c) throws Exception
    {
        final FutureTask<T> t = new FutureTask<>(c);
        Platform.runLater(t);
        return t.get(10, TimeUnit.SECONDS);
    }

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(60, TimeUnit.SECONDS);
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException
    {
        final long deadline = System.nanoTime() + LOAD.toNanos();
        while (!condition.getAsBoolean())
        {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(20);
        }
    }
}
