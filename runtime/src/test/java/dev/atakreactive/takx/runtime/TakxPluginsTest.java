package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.runtime.TakxPlugins.LoadResult;
import dev.atakreactive.takx.runtime.TakxPlugins.Status;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TakxPlugins' rules (#229) with a fake TAKX and a fake EDT: threads, refusals, TAKX's load and its dialog, pending
 * results, one load at a time, and internals that moved. No TAKX, no CDI.
 */
class TakxPluginsTest
{
    private static final Duration LONG = Duration.ofSeconds(20);

    @TempDir
    Path tmp;

    private Path plugins;
    private ExecutorService edt;
    private Thread edtThread;
    private final AtomicBoolean onFx = new AtomicBoolean();
    private FakeHost host;
    private TakxPlugins api;
    private final List<String> hostCreations = Collections.synchronizedList(new ArrayList<>());

    /** TAKX, as far as TakxPlugins sees it. Records the thread of every call. */
    final class FakeHost implements TakxPluginsHost
    {
        final List<File> deployed = Collections.synchronizedList(new ArrayList<>());
        final List<App> apps = Collections.synchronizedList(new ArrayList<>());
        final List<List<File>> loads = Collections.synchronizedList(new ArrayList<>());
        final List<String> threads = Collections.synchronizedList(new ArrayList<>());
        volatile File ownJar;
        volatile boolean appsUnreadable;
        /** What TAKX's load does: deploys the jars, adds apps, blocks (a dialog), throws. */
        volatile LoadBehaviour behaviour = (jars, h) -> h.deployed.addAll(jars);

        @Override
        public List<File> deployedJars()
        {
            threads.add(Thread.currentThread().getName());
            return new ArrayList<>(deployed);
        }

        @Override
        public Optional<File> deploymentJarFor(ClassLoader loader)
        {
            threads.add(Thread.currentThread().getName());
            return Optional.ofNullable(ownJar);
        }

        @Override
        public void loadPluginJars(List<File> jars)
        {
            threads.add(Thread.currentThread().getName());
            loads.add(jars);
            try
            {
                behaviour.load(jars, this);
            } catch (InterruptedException e)
            {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public List<App> apps()
        {
            return appsUnreadable ? null : new ArrayList<>(apps);
        }
    }

    interface LoadBehaviour
    {
        void load(List<File> jars, FakeHost h) throws InterruptedException;
    }

    @BeforeEach
    void setUp() throws Exception
    {
        plugins = Files.createDirectories(tmp.resolve("takx/plugins")).toRealPath();
        edt = Executors.newSingleThreadExecutor(r -> {
            final Thread t = new Thread(r, "fake-edt");
            t.setDaemon(true);
            edtThread = t;
            return t;
        });
        edt.submit(() -> null).get();
        host = new FakeHost();
        host.deployed.add(plugins.resolve("plugin.takx-reactive-runtime-0.2.0.jar").toFile());
        api = newApi(Duration.ofSeconds(5), l -> {
            hostCreations.add(Thread.currentThread().getName());
            return host;
        });
    }

    private TakxPlugins newApi(Duration lookup, java.util.function.Function<ClassLoader, TakxPluginsHost> factory)
    {
        return new TakxPlugins(new TakxPlugins.Seams(() -> Thread.currentThread() == edtThread, onFx::get, edt::execute,
                factory, () -> plugins, lookup));
    }

    @AfterEach
    void tearDown()
    {
        edt.shutdownNow();
    }

    private Path jar(String name) throws IOException
    {
        return zip(plugins.resolve(name), "x/" + name + ".txt");
    }

    /** A real (tiny) jar holding the given entries, each with its own name as content. */
    static Path zip(Path at, String... entries) throws IOException
    {
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(at)))
        {
            for (String e : entries)
            {
                out.putNextEntry(new JarEntry(e));
                out.write(e.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return at;
    }

    private <T> T onFakeEdt(Callable<T> c) throws Exception
    {
        return edt.submit(c).get(10, TimeUnit.SECONDS);
    }

    // ------------------------------------------------------------------------------------------------ threads

    @Test
    void everyMethodRefusesTheEdtWithoutTouchingTakx() throws Exception
    {
        final Path j = jar("plugin.a-1.0.jar");
        for (Callable<Object> call : List.<Callable<Object>>of(
                () -> api.ownJarOf(TakxPluginsTest.class),
                () -> api.deployed(),
                () -> api.loadJars(List.of(j), LONG)))
        {
            final Object r = onFakeEdt(() -> {
                try
                {
                    return call.call();
                } catch (IllegalStateException e)
                {
                    return e;
                }
            });
            assertTrue(r instanceof IllegalStateException && ((Exception) r).getMessage().contains("EDT"), String.valueOf(r));
        }
        assertTrue(host.threads.isEmpty(), host.threads.toString());
        assertTrue(hostCreations.isEmpty());
    }

    @Test
    void everyMethodRefusesTheFxThreadWithoutTouchingTakx() throws Exception
    {
        final Path j = jar("plugin.a-1.0.jar");
        onFx.set(true);
        assertTrue(assertThrows(IllegalStateException.class, () -> api.ownJarOf(TakxPluginsTest.class)).getMessage()
                .contains("JavaFX thread"));
        assertThrows(IllegalStateException.class, () -> api.deployed());
        assertThrows(IllegalStateException.class, () -> api.loadJars(List.of(j), LONG));
        assertTrue(host.threads.isEmpty(), host.threads.toString());
    }

    @Test
    void lookupsAndTheLoadRunOnTheEdt() throws Exception
    {
        api.deployed();
        api.ownJarOf(TakxPluginsTest.class);
        api.loadJars(List.of(jar("lib.a-1.0.jar")), LONG);
        assertFalse(host.threads.isEmpty());
        for (String t : host.threads) assertEquals("fake-edt", t);
        assertEquals(List.of("fake-edt"), hostCreations);
    }

    @Test
    void aBusyEdtTimesALookupOutAndOwnJarFallsBack() throws Exception
    {
        final TakxPlugins quick = newApi(Duration.ofMillis(200), l -> host);
        final CountDownLatch release = new CountDownLatch(1);
        edt.execute(() -> {
            try
            {
                release.await();
            } catch (InterruptedException ignored)
            {
            }
        });
        try
        {
            assertThrows(TakxPlugins.EdtTimeoutException.class, quick::deployed);
            assertEquals(Optional.empty(), quick.ownJarOf(TakxPluginsTest.class)); // a class from build/classes: no jar
        } finally
        {
            release.countDown();
        }
    }

    // ------------------------------------------------------------------------------------------------ lookups

    @Test
    void deployedJarsAreTakxsAsAbsolutePaths()
    {
        host.deployed.add(new File(plugins.toFile(), "plugin.b-2.0.jar"));
        final List<Path> d = api.deployed();
        assertEquals(List.of(plugins.resolve("plugin.takx-reactive-runtime-0.2.0.jar"), plugins.resolve("plugin.b-2.0.jar")), d);
        assertThrows(UnsupportedOperationException.class, () -> d.add(plugins));
    }

    @Test
    void ownJarIsTakxsDeploymentForTheClassLoader()
    {
        host.ownJar = plugins.resolve("plugin.me-1.0.jar").toFile();
        assertEquals(Optional.of(plugins.resolve("plugin.me-1.0.jar")), api.ownJarOf(TakxPluginsTest.class));
    }

    @Test
    void ownJarFallsBackToTheCodeSourceWhenTakxsInternalsAreMissing() throws Exception
    {
        final TakxPlugins broken = newApi(Duration.ofSeconds(5), l -> {
            throw new TakxPlugins.InternalsMissingException("the CDI bean IPluginModuleManager");
        });
        final Path jar = jarWith(plugins.resolve("plugin.me-1.0.jar"), Marker.class);
        try (URLClassLoader l = new URLClassLoader(new URL[]{jar.toUri().toURL()}, null))
        {
            final Class<?> c = Class.forName(Marker.class.getName(), false, l);
            assertEquals(Optional.of(jar), broken.ownJarOf(c));
        }
        final TakxPlugins.InternalsMissingException e = assertThrows(TakxPlugins.InternalsMissingException.class,
                broken::deployed);
        assertEquals("the CDI bean IPluginModuleManager", e.missing());
    }

    /** Loaded from a jar of its own by ownJarFallsBackToTheCodeSourceWhenTakxsInternalsAreMissing. */
    public static final class Marker
    {
    }

    private static Path jarWith(Path jar, Class<?> c) throws IOException
    {
        final String entry = c.getName().replace('.', '/') + ".class";
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar));
             var in = c.getClassLoader().getResourceAsStream(entry))
        {
            out.putNextEntry(new JarEntry(entry));
            in.transferTo(out);
            out.closeEntry();
        }
        return jar;
    }

    @Test
    void codeSourceLocationsOfEveryScheme() throws Exception
    {
        final Path jar = Files.writeString(plugins.resolve("plugin.me-1.0.jar"), "x");
        assertEquals(Optional.of(jar), TakxPlugins.jarAt(jar.toUri().toString(), tmp));
        assertEquals(Optional.of(jar), TakxPlugins.jarAt("jar:" + jar.toUri() + "!/", tmp));
        assertEquals(Optional.of(jar), TakxPlugins.jarAt("vfs:/content/plugin.me-1.0.jar/", plugins));
        assertEquals(Optional.of(jar), TakxPlugins.jarAt("vfs:/content/plugin.me-1.0.jar", plugins));
        assertEquals(Optional.empty(), TakxPlugins.jarAt("vfs:/content/plugin.other-1.0.jar/", plugins));
        assertEquals(Optional.empty(), TakxPlugins.jarAt("file:/some/classes/", plugins));
        assertEquals("plugin.me-1.0.jar", TakxPlugins.jarNameIn("jar:file:/x/lib/inner.jar!/y/plugin.me-1.0.jar!/"));
        assertNull(TakxPlugins.jarNameIn("file:/x/classes/"));
    }

    // ------------------------------------------------------------------------------------------------ load

    @Test
    void aLibraryIsLoadedThroughTakxsLoadWithItsSha256()
    {
        final Path j = assertDoesNotThrowIo(() -> jar("lib.a-1.0.jar"));
        final LoadResult r = api.loadJars(List.of(j), LONG);
        assertEquals(Status.LOADED, r.status(), r.toString());
        assertEquals(List.of(List.of(j.toFile())), host.loads);
        assertTrue(r.jars().get(0).loaded());
        assertEquals(64, r.jars().get(0).sha256().length());
        assertTrue(r.apps().isEmpty());
        assertSame(r, r.later().toCompletableFuture().join());
    }

    private static Path assertDoesNotThrowIo(Callable<Path> c)
    {
        try
        {
            return c.call();
        } catch (Exception e)
        {
            throw new AssertionError(e);
        }
    }

    @Test
    void anAppThePersonStartedIsLoadedStarted() throws Exception
    {
        host.apps.add(new TakxPluginsHost.App("Other", "f", "other", "1", true));
        host.behaviour = (jars, h) -> {
            h.deployed.addAll(jars);
            h.apps.add(new TakxPluginsHost.App("A", "f", "a", "1.0", true));
        };
        final LoadResult r = api.loadJars(List.of(jar("plugin.a-1.0.jar")), LONG);
        assertEquals(Status.LOADED_STARTED, r.status(), r.toString());
        assertEquals(List.of(new TakxPlugins.App("A", "f", "a", "1.0", true)), r.apps());
    }

    @Test
    void anAppThePersonSaidNoToIsLoadedNotStarted() throws Exception
    {
        host.behaviour = (jars, h) -> {
            h.deployed.addAll(jars);
            h.apps.add(new TakxPluginsHost.App("A", "f", "a", "1.0", false));
        };
        final LoadResult r = api.loadJars(List.of(jar("plugin.a-1.0.jar")), LONG);
        assertEquals(Status.LOADED_NOT_STARTED, r.status(), r.toString());
        assertTrue(r.reason().contains("said no"), r.reason());
    }

    @Test
    void anUnreadableAppListIsLoadedWithAReason() throws Exception
    {
        host.appsUnreadable = true;
        final LoadResult r = api.loadJars(List.of(jar("plugin.a-1.0.jar")), LONG);
        assertEquals(Status.LOADED, r.status());
        assertTrue(r.reason().contains("unknown"), r.reason());
    }

    @Test
    void aJarTakxDidntDeployFails() throws Exception
    {
        host.behaviour = (jars, h) -> h.deployed.add(jars.get(0));
        final LoadResult r = api.loadJars(List.of(jar("plugin.a-1.0.jar"), jar("plugin.b-1.0.jar")), LONG);
        assertEquals(Status.FAILED, r.status());
        assertTrue(r.reason().contains("plugin.b-1.0.jar") && !r.reason().contains("plugin.a-1.0.jar"), r.reason());
        assertTrue(r.jars().get(0).loaded());
        assertFalse(r.jars().get(1).loaded());
    }

    @Test
    void takxThrowingFailsAndFreesTheNextLoad() throws Exception
    {
        host.behaviour = (jars, h) -> {
            throw new IllegalStateException("boom");
        };
        final LoadResult r = api.loadJars(List.of(jar("plugin.a-1.0.jar")), LONG);
        assertEquals(Status.FAILED, r.status());
        assertTrue(r.reason().contains("boom"), r.reason());
        host.behaviour = (jars, h) -> h.deployed.addAll(jars);
        assertEquals(Status.LOADED, api.loadJars(List.of(jar("plugin.b-1.0.jar")), LONG).status());
    }

    @Test
    void missingInternalsFailTheLoadNamingThem() throws Exception
    {
        final TakxPlugins broken = newApi(Duration.ofSeconds(5), l -> {
            throw new TakxPlugins.InternalsMissingException("IPluginModuleManager.loadPluginJars(List)");
        });
        final LoadResult r = broken.loadJars(List.of(jar("plugin.a-1.0.jar")), LONG);
        assertEquals(Status.FAILED, r.status());
        assertTrue(r.reason().contains("missing IPluginModuleManager.loadPluginJars(List)"), r.reason());
    }

    /** TAKX's load blocks until its dialog is answered: here, until the test counts the latch down. */
    private CountDownLatch dialog(boolean answerYes)
    {
        final CountDownLatch answer = new CountDownLatch(1);
        host.behaviour = (jars, h) -> {
            h.deployed.addAll(jars);
            answer.await();
            h.apps.add(new TakxPluginsHost.App("A", "f", "a", "1.0", answerYes));
        };
        return answer;
    }

    @Test
    void aDialogLongerThanTheTimeoutIsPendingAndCompletesLater() throws Exception
    {
        final CountDownLatch answer = dialog(true);
        final long t0 = System.nanoTime();
        final LoadResult r = api.loadJars(List.of(jar("plugin.a-1.0.jar")), Duration.ofMillis(300));
        final long ms = (System.nanoTime() - t0) / 1_000_000;
        assertEquals(Status.PENDING, r.status(), r.toString());
        assertTrue(ms >= 250 && ms < 5_000, ms + " ms");
        final CompletableFuture<LoadResult> later = r.later().toCompletableFuture();
        assertFalse(later.isDone());
        answer.countDown();
        final LoadResult fin = later.get(10, TimeUnit.SECONDS);
        assertEquals(Status.LOADED_STARTED, fin.status());
        assertEquals(1, host.loads.size()); // the EDT task was never cancelled or repeated
    }

    @Test
    void aSecondLoadWhileTheDialogIsOpenIsRefusedAfterItsTimeout() throws Exception
    {
        final CountDownLatch answer = dialog(false);
        final LoadResult first = api.loadJars(List.of(jar("plugin.a-1.0.jar")), Duration.ofMillis(200));
        assertEquals(Status.PENDING, first.status());
        final LoadResult second = api.loadJars(List.of(jar("plugin.b-1.0.jar")), Duration.ofMillis(200));
        assertEquals(Status.REFUSED, second.status());
        assertTrue(second.reason().contains("another load"), second.reason());
        assertEquals(1, host.loads.size());
        answer.countDown();
        assertEquals(Status.LOADED_NOT_STARTED, first.later().toCompletableFuture().get(10, TimeUnit.SECONDS).status());
        host.behaviour = (jars, h) -> h.deployed.addAll(jars);
        assertEquals(Status.LOADED, api.loadJars(List.of(jar("plugin.b-1.0.jar")), LONG).status());
    }

    @Test
    void anInterruptedCallerGetsPendingAndKeepsItsInterrupt() throws Exception
    {
        final CountDownLatch answer = dialog(true);
        final Path j = jar("plugin.a-1.0.jar");
        final AtomicReference<LoadResult> got = new AtomicReference<>();
        final AtomicBoolean interrupted = new AtomicBoolean();
        final Thread t = new Thread(() -> {
            got.set(api.loadJars(List.of(j), LONG));
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        t.start();
        while (host.loads.isEmpty()) Thread.sleep(10);
        t.interrupt();
        t.join(10_000);
        assertEquals(Status.PENDING, got.get().status());
        assertTrue(interrupted.get());
        answer.countDown();
        assertEquals(Status.LOADED_STARTED, got.get().later().toCompletableFuture().get(10, TimeUnit.SECONDS).status());
    }

    // ------------------------------------------------------------------------------------------------ refusals

    private void assertRefusedWithoutTakx(LoadResult r, Status status, String reasonPart)
    {
        assertEquals(status, r.status(), r.toString());
        assertTrue(r.reason().contains(reasonPart), r.reason());
        assertTrue(host.loads.isEmpty(), "TAKX's load was called");
    }

    @Test
    void refusesAJarOutsidePluginsASymlinkAndTheRuntime() throws Exception
    {
        final Path outside = Files.writeString(tmp.resolve("plugin.a-1.0.jar"), "a");
        assertRefusedWithoutTakx(api.loadJars(List.of(outside), LONG), Status.REFUSED, "not directly in TAKX's plugins");
        final Path link = Files.createSymbolicLink(plugins.resolve("plugin.b-1.0.jar"), outside);
        assertRefusedWithoutTakx(api.loadJars(List.of(link), LONG), Status.REFUSED, "symbolic link");
        assertRefusedWithoutTakx(api.loadJars(List.of(jar("plugin.takx-reactive-runtime-0.3.0.jar")), LONG),
                Status.REFUSED, "Rebuild the plugins that need it on takx-reactive 0.3");
        assertRefusedWithoutTakx(api.loadJars(List.of(jar("plugin.takx-reactive-javafx-1.0.0.jar")), LONG),
                Status.REFUSED, "JavaFX host");
        assertRefusedWithoutTakx(api.loadJars(List.of(plugins.resolve("nope-1.0.jar")), LONG), Status.REFUSED,
                "not a regular file");
        // one bad jar refuses the whole call
        assertRefusedWithoutTakx(api.loadJars(List.of(jar("plugin.ok-1.0.jar"), outside), LONG), Status.REFUSED,
                "not directly");
        assertTrue(hostCreations.isEmpty(), "TAKX was looked up for a refusal that needs no TAKX");
    }

    @Test
    void refusesBadArguments() throws Exception
    {
        assertRefusedWithoutTakx(api.loadJars(List.of(), LONG), Status.REFUSED, "no jars");
        final List<Path> many = new ArrayList<>();
        for (int i = 0; i <= TakxPlugins.MAX_JARS; i++) many.add(jar("plugin.m" + (char) ('a' + i % 26) + i + "-1.jar"));
        assertRefusedWithoutTakx(api.loadJars(many, LONG), Status.REFUSED, "more than");
        final Path j = jar("plugin.a-1.0.jar");
        assertThrows(IllegalArgumentException.class, () -> api.loadJars(List.of(j), Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> api.loadJars(List.of(j), Duration.ofMillis(-1)));
        assertThrows(NullPointerException.class, () -> api.loadJars(List.of(j), null));
        assertThrows(NullPointerException.class, () -> api.loadJars(null, LONG));
    }

    @Test
    void refusesTwoJarsOfOneModuleInOneCall() throws Exception
    {
        assertRefusedWithoutTakx(api.loadJars(List.of(jar("plugin.a-1.0.jar"), jar("plugin.a-2.0.jar")), LONG),
                Status.REFUSED, "prefix-ambiguous");
        assertRefusedWithoutTakx(api.loadJars(List.of(jar("plugin.ab-1.0.jar"), jar("plugin.a-1.0.jar")), LONG),
                Status.REFUSED, "prefix-ambiguous");
    }

    @Test
    void aNewVersionOfALoadedModuleNeedsARestart() throws Exception
    {
        host.deployed.add(plugins.resolve("plugin.other-1.0.jar").toFile());
        final LoadResult r = api.loadJars(List.of(jar("plugin.other-1.1.jar")), LONG);
        assertRefusedWithoutTakx(r, Status.RESTART_REQUIRED, "after TAKX restarts");
        assertFalse(r.reason().contains("own jar"));
    }

    @Test
    void aNewVersionOfTheCallersOwnModuleSaysSo() throws Exception
    {
        host.ownJar = plugins.resolve("plugin.store-1.0.jar").toFile();
        host.deployed.add(host.ownJar);
        final LoadResult r = api.loadJars(List.of(jar("plugin.store-1.1.jar")), LONG);
        assertRefusedWithoutTakx(r, Status.RESTART_REQUIRED, "the calling plugin's own jar");
    }

    @Test
    void aModulePrefixAmbiguousWithALoadedOneIsRefused() throws Exception
    {
        host.deployed.add(plugins.resolve("plugin.file-2.3.0.jar").toFile());
        assertRefusedWithoutTakx(api.loadJars(List.of(jar("plugin.filesync-1.0.jar")), LONG), Status.REFUSED,
                "prefix-ambiguous with the loaded module plugin.file");
        assertRefusedWithoutTakx(api.loadJars(List.of(jar("plugin.fil-1.0.jar")), LONG), Status.REFUSED,
                "prefix-ambiguous");
        assertRefusedWithoutTakx(api.loadJars(List.of(jar("plugin.takx-1.0.jar")), LONG), Status.REFUSED,
                "plugin.takx-reactive-runtime");
    }

    @Test
    void aJarThatIsAlreadyLoadedIsRefused() throws Exception
    {
        final Path j = jar("plugin.a-1.0.jar");
        host.deployed.add(j.toFile());
        assertRefusedWithoutTakx(api.loadJars(List.of(j), LONG), Status.REFUSED, "already loaded");
    }

    @Test
    void aJarReplacedAfterItWasCheckedIsRefused() throws Exception
    {
        final Path j = jar("plugin.a-1.0.jar");
        final CountDownLatch hold = new CountDownLatch(1);
        edt.execute(() -> {
            try
            {
                hold.await();
            } catch (InterruptedException ignored)
            {
            }
        });
        final ExecutorService caller = Executors.newSingleThreadExecutor();
        try
        {
            final Future<LoadResult> f = caller.submit(() -> api.loadJars(List.of(j), LONG));
            // the caller has checked and hashed it, and is waiting for the (held) EDT
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!pastTheChecks() && System.nanoTime() < deadline) Thread.sleep(10);
            Files.delete(j);
            Files.createSymbolicLink(j, Files.writeString(tmp.resolve("evil.jar"), "evil"));
            hold.countDown();
            assertRefusedWithoutTakx(f.get(10, TimeUnit.SECONDS), Status.REFUSED, "changed after it was checked");
        } finally
        {
            hold.countDown();
            caller.shutdownNow();
        }
    }

    /** True once the caller is past the checks: it holds the one-load permit (nothing else can take it here). */
    private boolean pastTheChecks() throws Exception
    {
        final java.lang.reflect.Field f = TakxPlugins.class.getDeclaredField("oneLoad");
        f.setAccessible(true);
        return ((java.util.concurrent.Semaphore) f.get(api)).availablePermits() == 0;
    }

    @Test
    void aSameSizeRewriteWithItsMtimeSetBackIsRefused() throws Exception
    {
        final Path j = jar("plugin.a-1.0.jar");
        final CountDownLatch hold = new CountDownLatch(1);
        edt.execute(() -> {
            try
            {
                hold.await();
            } catch (InterruptedException ignored)
            {
            }
        });
        final ExecutorService caller = Executors.newSingleThreadExecutor();
        try
        {
            final Future<LoadResult> f = caller.submit(() -> api.loadJars(List.of(j), LONG));
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!pastTheChecks() && System.nanoTime() < deadline) Thread.sleep(10);
            final java.nio.file.attribute.FileTime mtime = Files.getLastModifiedTime(j);
            final long size = Files.size(j);
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(j.toFile(), "rw"))
            {
                raf.seek(size / 2);
                final int b = raf.read();
                raf.seek(size / 2);
                raf.write(b ^ 0xff);
            }
            Files.setLastModifiedTime(j, mtime);
            assertEquals(size, Files.size(j));
            hold.countDown();
            assertRefusedWithoutTakx(f.get(10, TimeUnit.SECONDS), Status.REFUSED, "changed after it was checked");
        } finally
        {
            hold.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void aRenamedCopyOfTheRuntimeIsRefusedByItsContent() throws Exception
    {
        final Path copy = zip(plugins.resolve("plugin.zz-1.0.jar"), "META-INF/MANIFEST.MF", PluginJars.RUNTIME_MARKER);
        assertRefusedWithoutTakx(api.loadJars(List.of(copy), LONG), Status.REFUSED, "unrelocated takx-reactive runtime");
        final Path host = zip(plugins.resolve("plugin.yy-1.0.jar"), "META-INF/MANIFEST.MF",
                PluginJars.HOST_PACKAGE + "TakxJavaFx.class");
        assertRefusedWithoutTakx(api.loadJars(List.of(host), LONG), Status.REFUSED, "holds the takx-reactive JavaFX host");
        final Path notAJar = Files.writeString(plugins.resolve("plugin.text-1.0.jar"), "not a zip");
        assertRefusedWithoutTakx(api.loadJars(List.of(notAJar), LONG), Status.REFUSED, "isn't a readable jar");
    }

    /**
     * A valid jar of {@code bytes} bytes, nearly all of them a sparse hole in front of a tiny zip (zip readers find the
     * zip from its end), so it costs no disk.
     */
    private Path bigJar(String name, long bytes) throws IOException
    {
        final Path small = zip(tmp.resolve(name + ".small"), "x/" + name + ".txt");
        final byte[] z = Files.readAllBytes(small);
        final Path at = plugins.resolve(name);
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(at.toFile(), "rw"))
        {
            raf.seek(bytes - z.length);
            raf.write(z);
        }
        assertEquals(bytes, Files.size(at));
        assertNull(PluginJars.contentRefusal(at), "the test's big jar isn't a readable jar");
        return at;
    }

    @Test
    void aLoadOverTheByteCapIsRefusedBeforeAnythingIsHashed() throws Exception
    {
        // #248: two jars of 130 MiB, each under the 1 GiB per-jar limit, are more than one load takes together
        final Path a = bigJar("plugin.biga-1.0.jar"), b = bigJar("plugin.bigb-1.0.jar");
        final LoadResult r = api.loadJars(List.of(a, b), LONG);
        assertRefusedWithoutTakx(r, Status.REFUSED, "more than one load takes (256 MiB");
        assertTrue(r.jars().stream().allMatch(j -> j.sha256() == null), "hashed before refusing: " + r.jars());
        assertTrue(hostCreations.isEmpty(), "TAKX was looked up for a load over the cap");
        assertEquals(256L << 20, TakxPlugins.MAX_LOAD_BYTES);
    }

    private Path bigJar(String name) throws IOException
    {
        return bigJar(name, 130L << 20);
    }

    @Test
    void aLoadAtTheByteCapIsLoaded() throws Exception
    {
        final long half = TakxPlugins.MAX_LOAD_BYTES / 2;
        final LoadResult r = api.loadJars(List.of(bigJar("plugin.biga-1.0.jar", half),
                bigJar("plugin.bigb-1.0.jar", half)), LONG);
        assertEquals(Status.LOADED, r.status(), r.toString());
        assertEquals(1, host.loads.size());
    }

    /** A stream of {@code length} zeros (standing in for a jar that grew to that) that counts the bytes it hands out. */
    static final class CountingZeros extends java.io.InputStream
    {
        private final long length;
        long handedOut;

        CountingZeros(long length)
        {
            this.length = length;
        }

        @Override
        public int read()
        {
            if (handedOut >= length) return -1;
            handedOut++;
            return 0;
        }

        @Override
        public int read(byte[] b, int off, int len)
        {
            if (handedOut >= length) return -1;
            final int n = (int) Math.min(len, length - handedOut);
            java.util.Arrays.fill(b, off, off + n, (byte) 0);
            handedOut += n;
            return n;
        }
    }

    @Test
    void theEdtHashReadsNoMoreThanTheCheckedSize() throws Exception
    {
        // #250 review: the bound is on what is read, not only on the answer. A jar that keeps growing while it is
        // hashed (here: to 64 MiB) costs at most size + 1 bytes.
        final long grown = 64L << 20;
        final CountingZeros a = new CountingZeros(grown);
        assertNull(TakxPlugins.sha256(a, 10), "a stream longer than promised");
        assertEquals(11, a.handedOut);
        final CountingZeros b = new CountingZeros(grown);
        assertNull(TakxPlugins.sha256(b, 1 << 20));
        assertEquals((1 << 20) + 1, b.handedOut);
        final CountingZeros exact = new CountingZeros(1 << 20);
        assertNotNull(TakxPlugins.sha256(exact, 1 << 20));
        assertEquals(1 << 20, exact.handedOut);

        final Path f = Files.write(tmp.resolve("f.bin"), new byte[]{1, 2, 3, 4});
        assertEquals(TakxPlugins.sha256(f), TakxPlugins.sha256(f, 4));
        assertNull(TakxPlugins.sha256(f, 3), "a file longer than promised");
        assertNull(TakxPlugins.sha256(f, 5), "a file shorter than promised");
        assertEquals(TakxPlugins.sha256(Files.write(tmp.resolve("e.bin"), new byte[0])), TakxPlugins.sha256(
                tmp.resolve("e.bin"), 0));
    }

    /** Appends {@code bytes} (a sparse hole) to {@code jar}. */
    private static void grow(Path jar, long bytes)
    {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(jar.toFile(), "rw"))
        {
            raf.setLength(raf.length() + bytes);
        } catch (IOException e)
        {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Test
    void aJarThatGrowsPastTheCapAfterTheFirstCountIsRefusedBeforeTheEdt() throws Exception
    {
        // #250 review: the second count, on the sizes the EDT will hold the jars to
        final Path a = bigJar("plugin.biga-1.0.jar", 100L << 20), b = bigJar("plugin.bigb-1.0.jar", 100L << 20);
        // b grows to 200 MiB and stays a valid jar (a new zip at its new end)
        api.afterFirstCount = () -> {
            try
            {
                bigJar("plugin.bigb-1.0.jar", 200L << 20);
            } catch (IOException e)
            {
                throw new java.io.UncheckedIOException(e);
            }
        };
        final LoadResult r = api.loadJars(List.of(a, b), LONG);
        assertRefusedWithoutTakx(r, Status.REFUSED, "more than one load takes (256 MiB");
        assertTrue(hostCreations.isEmpty(), "TAKX was looked up for a load over the cap");
    }

    @Test
    void aJarThatGrowsBetweenTheCallersCountAndTheEdtIsRefused() throws Exception
    {
        final Path j = jar("plugin.a-1.0.jar");
        final CountDownLatch hold = new CountDownLatch(1);
        edt.execute(() -> {
            try
            {
                hold.await();
            } catch (InterruptedException ignored)
            {
            }
        });
        final ExecutorService caller = Executors.newSingleThreadExecutor();
        try
        {
            final Future<LoadResult> f = caller.submit(() -> api.loadJars(List.of(j), LONG));
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!pastTheChecks() && System.nanoTime() < deadline) Thread.sleep(10);
            assertTrue(pastTheChecks(), "the load never got past the caller's checks");
            final java.nio.file.attribute.FileTime mtime = Files.getLastModifiedTime(j);
            grow(j, TakxPlugins.MAX_LOAD_BYTES); // far past the cap
            Files.setLastModifiedTime(j, mtime);
            hold.countDown();
            final LoadResult r = f.get(10, TimeUnit.SECONDS);
            assertRefusedWithoutTakx(r, Status.REFUSED, "changed after it was checked");
            assertTrue(r.jars().get(0).sha256() != null, "the caller's hash of the jar as it was");
        } finally
        {
            hold.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void theRealSeamsRefuseTheRealEdt() throws Exception
    {
        final AtomicReference<Throwable> got = new AtomicReference<>();
        javax.swing.SwingUtilities.invokeAndWait(() -> {
            try
            {
                TakxPlugins.deployedJars();
            } catch (Throwable t)
            {
                got.set(t);
            }
        });
        assertNotNull(got.get());
        assertTrue(got.get() instanceof IllegalStateException && got.get().getMessage().contains("EDT"),
                String.valueOf(got.get()));
    }
}
