package dev.atakreactive.takx.runtime;

import dev.atakreactive.takx.runtime.fakemm.Deployment;
import dev.atakreactive.takx.runtime.fakemm.IPluginModuleManager;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** TAKX's plugin module manager by reflection (#229), against stand-ins with the same shape. */
class TakxModuleManagerTest
{
    private static final String FAKE = "dev.atakreactive.takx.runtime.fakemm";
    private static final String FAKE_MOVED = "dev.atakreactive.takx.runtime.fakemm2";
    private static final String FAKE_OTHER = "dev.atakreactive.takx.runtime.fakemm3";
    private static final List<ClassLoader> LOADERS = Arrays.asList(null, TakxModuleManagerTest.class.getClassLoader());

    private static Set<String> packages(String... names)
    {
        return new LinkedHashSet<>(Arrays.asList(names));
    }

    /** A manager that records loads and answers from a list of deployments. */
    static final class Fake implements IPluginModuleManager
    {
        final List<Deployment> deployments = new ArrayList<>();
        final List<List<File>> loads = new ArrayList<>();
        RuntimeException throwOnLoad;
        ClassLoader askedFor;
        Deployment forLoader;

        @Override
        public void loadPluginJars(List<File> jars)
        {
            if (throwOnLoad != null) throw throwOnLoad;
            loads.add(jars);
        }

        @Override
        public List<Deployment> getAllKnownDeployments()
        {
            return deployments;
        }

        @Override
        public Optional<Deployment> findDeploymentForClassLoader(ClassLoader loader)
        {
            askedFor = loader;
            return Optional.ofNullable(forLoader);
        }
    }

    @Test
    void findsTheInterfaceBySimpleNameAmongTheLoadersPackages()
    {
        assertSame(IPluginModuleManager.class, TakxModuleManager.findType(packages("java.lang", FAKE), LOADERS, List.of()));
    }

    @Test
    void listsThePackagesALoaderHasDefined()
    {
        assertTrue(IPluginModuleManager.class.getName().startsWith(FAKE)); // loads it, defining its package
        assertTrue(TakxModuleManager.packagesOf(LOADERS).contains(FAKE));
        assertTrue(TakxModuleManager.packagesOf(Arrays.asList(null, null)).isEmpty());
    }

    /** A loader of its own over the test classes, like a plugin module's (or TAKX's) loader: it defines what it loads. */
    private static java.net.URLClassLoader isolated() throws Exception
    {
        final java.net.URL classes = IPluginModuleManager.class.getProtectionDomain().getCodeSource().getLocation();
        return new java.net.URLClassLoader(new java.net.URL[]{classes}, null);
    }

    @Test
    void anEnvironmentLoaderThatCantSeeItFallsThroughToTakxsWindowLoader() throws Exception
    {
        // TAKX 5.8.0 injects a proxy whose loader can't see the interface; TAKX's main frame's loader can (#228)
        try (java.net.URLClassLoader blind = new java.net.URLClassLoader(new java.net.URL[0], null))
        {
            final ClassLoader frame = TakxModuleManagerTest.class.getClassLoader();
            assertThrows(ClassNotFoundException.class,
                    () -> Class.forName(IPluginModuleManager.class.getName(), false, blind));
            assertSame(IPluginModuleManager.class, TakxModuleManager.findType(packages(FAKE), List.of(blind, frame),
                    List.of()));
            assertThrows(TakxPlugins.InternalsMissingException.class,
                    () -> TakxModuleManager.findType(packages(FAKE), List.of(blind), List.of()));
        }
    }

    /** Stands in for the module system's module loader: compared by identity only. */
    static final class FakeModuleLoader
    {
    }

    /** Stands in for the module system's module: says which module loader made it. */
    static final class FakeModule
    {
        private final FakeModuleLoader loader;

        FakeModule(FakeModuleLoader loader)
        {
            this.loader = loader;
        }

        public FakeModuleLoader getModuleLoader()
        {
            return loader;
        }
    }

    /** Stands in for the class TAKX's module class loaders are: says what it is, and has its module. */
    static class TakxModuleClassLoader extends ClassLoader
    {
        private final String says;
        private final FakeModule module;

        TakxModuleClassLoader(String says, FakeModuleLoader by)
        {
            super(null);
            this.says = says;
            this.module = by == null ? null : new FakeModule(by);
        }

        public FakeModule getModule()
        {
            return module;
        }

        @Override
        public String toString()
        {
            return says;
        }
    }

    private static final String TAKX_CLIENT = "ThreadSafeClassLoader for " + TakxModuleManager.TAKX_CLIENT_LOADER;
    /** TAKX's application module loader, and the loader of TAKX's public API (one of its modules). */
    private static final FakeModuleLoader APPLICATION = new FakeModuleLoader();
    private static final ClassLoader API = new TakxModuleClassLoader("ThreadSafeClassLoader for Module \"takx-shared\" "
            + "from ApplicationModuleLoader", APPLICATION);

    @Test
    void onlyTakxsClientWindowsCountAsTakxsLoaders() throws Exception
    {
        try (java.net.URLClassLoader env = isolated(); java.net.URLClassLoader plugin = isolated())
        {
            final ClassLoader takxFrame = new TakxModuleClassLoader(TAKX_CLIENT, APPLICATION);
            final ClassLoader pluginFrame = new TakxModuleClassLoader("ThreadSafeClassLoader for Module "
                    + "\"plugin.store-1.0\" from PluginModuleLoader", new FakeModuleLoader());
            assertEquals(List.of(env, takxFrame), TakxModuleManager.takxLoaders(env, Arrays.asList(plugin, null,
                    pluginFrame, takxFrame, takxFrame), API));
            assertEquals(List.of(takxFrame), TakxModuleManager.takxLoaders(null, List.of(pluginFrame, takxFrame), API));
            assertTrue(TakxModuleManager.takxLoaders(null, List.of(plugin, pluginFrame), API).isEmpty());
            // without TAKX's API loader to compare with (or one without a module), no window counts; the environment's
            // loader still does
            assertEquals(List.of(env), TakxModuleManager.takxLoaders(env, List.of(takxFrame), null));
            assertEquals(List.of(env), TakxModuleManager.takxLoaders(env, List.of(takxFrame),
                    new TakxModuleClassLoader("no module", null)));
        }
    }

    @Test
    void aSecondTakxClientFromAnotherModuleLoaderIsNotTakxs()
    {
        // #250 review: a plugin can make another module loader of TAKX's own class through public API and have it load
        // a second "takx-client": a loader of exactly TAKX's class that says TAKX's name, from another module loader
        final ClassLoader second = new TakxModuleClassLoader(TAKX_CLIENT, new FakeModuleLoader());
        assertSame(API.getClass(), second.getClass());
        assertFalse(TakxModuleManager.isTakxClientLoader(second, API));
        assertTrue(TakxModuleManager.isTakxClientLoader(new TakxModuleClassLoader(TAKX_CLIENT, APPLICATION), API));
        assertTrue(TakxModuleManager.takxLoaders(null, List.of(second), API).isEmpty());
        assertSame(APPLICATION, TakxModuleManager.moduleLoaderOf(API));
        assertEquals(null, TakxModuleManager.moduleLoaderOf(new ClassLoader(null) {}));
    }

    @Test
    void aLoaderThatOnlyClaimsTakxsNameIsNotTakxs() throws Exception
    {
        // #248: a plugin can make a loader whose toString() is TAKX's client module's, as a plain ClassLoader or as a
        // subclass of TAKX's loader class; neither is of exactly TAKX's loader class
        final ClassLoader plain = new ClassLoader(null)
        {
            @Override
            public String toString()
            {
                return TAKX_CLIENT;
            }
        };
        // the subclass even has TAKX's own module loader: only the class rule stops it
        final ClassLoader subclass = new TakxModuleClassLoader("a plugin's", APPLICATION) // an anonymous subclass
        {
            @Override
            public String toString()
            {
                return TAKX_CLIENT;
            }
        };
        assertFalse(TakxModuleManager.isTakxClientLoader(plain, API));
        assertFalse(TakxModuleManager.isTakxClientLoader(subclass, API));
        assertTrue(TakxModuleManager.isTakxClientLoader(new TakxModuleClassLoader(TAKX_CLIENT, APPLICATION), API));
        assertTrue(TakxModuleManager.takxLoaders(null, List.of(plain, subclass), API).isEmpty());

        // end to end: the spoofing loader holds a look-alike and is a window's loader; with TAKX's environment loader
        // blind to the interface, the look-alike is neither searched nor accepted
        final java.net.URL classes = IPluginModuleManager.class.getProtectionDomain().getCodeSource().getLocation();
        try (java.net.URLClassLoader spoof = new java.net.URLClassLoader(new java.net.URL[]{classes}, null)
        {
            @Override
            public String toString()
            {
                return TAKX_CLIENT;
            }
        }; java.net.URLClassLoader blind = new java.net.URLClassLoader(new java.net.URL[0], null))
        {
            final Class<?> lookAlike = Class.forName(FAKE_OTHER + ".IPluginModuleManager", false, spoof);
            assertTrue(TakxModuleManager.isModuleManagerType(lookAlike));
            final List<ClassLoader> takx = TakxModuleManager.takxLoaders(blind, List.of(spoof), API);
            assertEquals(List.of(blind), takx);
            assertThrows(TakxPlugins.InternalsMissingException.class,
                    () -> TakxModuleManager.findType(takx, List.of(spoof)));
        }
    }

    @Test
    void anInterfaceNotDefinedByTakxsLoaderIsNotAccepted() throws Exception
    {
        // #248: the only candidate is a plugin's copy of the interface, under TAKX's package name; TAKX's own loader
        // can't see it. Only the "defined by one of TAKX's loaders" rule refuses it.
        try (java.net.URLClassLoader plugin = isolated();
             java.net.URLClassLoader blind = new java.net.URLClassLoader(new java.net.URL[0], null))
        {
            final Class<?> copy = Class.forName(IPluginModuleManager.class.getName(), false, plugin);
            assertTrue(TakxModuleManager.isModuleManagerType(copy));
            final TakxPlugins.InternalsMissingException e = assertThrows(TakxPlugins.InternalsMissingException.class,
                    () -> TakxModuleManager.findType(packages(FAKE), List.of(blind), List.of(plugin)));
            assertTrue(e.missing().contains("no package"), e.missing());
            // the same copy, defined by a loader that is TAKX's, is accepted
            assertSame(copy, TakxModuleManager.findType(packages(FAKE), List.of(blind, plugin), List.of()));
        }
    }

    @Test
    void aPluginsLookAlikeIsNeitherSearchedNorAccepted() throws Exception
    {
        try (java.net.URLClassLoader takx = isolated(); java.net.URLClassLoader plugin = isolated())
        {
            // TAKX's loader defines the real interface's package; a plugin's loader defines a look-alike in another
            final Class<?> real = Class.forName(IPluginModuleManager.class.getName(), false, takx);
            final Class<?> lookAlike = Class.forName(FAKE_OTHER + ".IPluginModuleManager", false, plugin);
            assertTrue(TakxModuleManager.isModuleManagerType(lookAlike));
            assertTrue(TakxModuleManager.packagesOf(List.of(plugin)).contains(FAKE_OTHER));
            // the plugin's loader is only a place to load from: its packages aren't searched, its classes not accepted
            assertSame(real, TakxModuleManager.findType(List.of(takx), List.of(plugin)));
            // even asked for by a name from TAKX's package, the plugin's own copy is not accepted
            Class.forName(IPluginModuleManager.class.getName(), false, plugin);
            assertSame(real, TakxModuleManager.findType(packages(FAKE), List.of(takx), List.of(plugin)));
            // TAKX's interface missing: the look-alike never becomes the match
            try (java.net.URLClassLoader blind = new java.net.URLClassLoader(new java.net.URL[0], null))
            {
                assertThrows(TakxPlugins.InternalsMissingException.class,
                        () -> TakxModuleManager.findType(packages(FAKE), List.of(blind), List.of(plugin)));
            }
        }
    }

    @Test
    void anInterfaceWithoutTheMethodsIsNotIt()
    {
        assertFalse(TakxModuleManager.isModuleManagerType(dev.atakreactive.takx.runtime.fakemm2.IPluginModuleManager.class));
        final TakxPlugins.InternalsMissingException e = assertThrows(TakxPlugins.InternalsMissingException.class,
                () -> TakxModuleManager.findType(packages(FAKE_MOVED, "java.util"), LOADERS, List.of()));
        assertTrue(e.missing().contains("IPluginModuleManager"), e.missing());
        assertTrue(e.getMessage().startsWith("TAKX's plugin internals moved: missing "), e.getMessage());
    }

    @Test
    void noPackageWithItFailsClosed()
    {
        assertThrows(TakxPlugins.InternalsMissingException.class,
                () -> TakxModuleManager.findType(packages("java.lang", "java.util"), LOADERS, List.of()));
    }

    @Test
    void twoCandidatesAreNeverGuessedBetween()
    {
        final TakxPlugins.InternalsMissingException e = assertThrows(TakxPlugins.InternalsMissingException.class,
                () -> TakxModuleManager.findType(packages(FAKE, FAKE_OTHER), LOADERS, List.of()));
        assertTrue(e.missing().contains("2 candidates"), e.missing());
    }

    @Test
    void listsTheDeployedJarsAndSkipsOnesWithoutAJar()
    {
        final Fake f = new Fake();
        f.deployments.add(new Deployment(new File("/p/plugins/a-1.0.jar")));
        f.deployments.add(new Deployment(null));
        f.deployments.add(new Deployment(new File("/p/plugins/b-2.jar")));
        final TakxModuleManager m = new TakxModuleManager(IPluginModuleManager.class, f);
        assertEquals(List.of(new File("/p/plugins/a-1.0.jar"), new File("/p/plugins/b-2.jar")), m.deployedJars());
    }

    @Test
    void findsTheDeploymentForAClassLoader()
    {
        final Fake f = new Fake();
        final TakxModuleManager m = new TakxModuleManager(IPluginModuleManager.class, f);
        final ClassLoader l = getClass().getClassLoader();
        assertEquals(Optional.empty(), m.deploymentJarFor(l));
        assertSame(l, f.askedFor);
        f.forLoader = new Deployment(new File("/p/plugins/me-1.jar"));
        assertEquals(Optional.of(new File("/p/plugins/me-1.jar")), m.deploymentJarFor(l));
    }

    @Test
    void loadsThroughLoadPluginJarsAndRethrowsTakxsExceptionsUnwrapped()
    {
        final Fake f = new Fake();
        final TakxModuleManager m = new TakxModuleManager(IPluginModuleManager.class, f);
        m.loadPluginJars(List.of(new File("/p/plugins/x-1.jar")));
        assertEquals(List.of(List.of(new File("/p/plugins/x-1.jar"))), f.loads);
        f.throwOnLoad = new IllegalArgumentException("takx says no");
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> m.loadPluginJars(List.of(new File("/p/plugins/y-1.jar"))));
        assertEquals("takx says no", e.getMessage());
    }

    @Test
    void aMissingBeanOrMethodFailsClosedNamingIt()
    {
        TakxPlugins.InternalsMissingException e = assertThrows(TakxPlugins.InternalsMissingException.class,
                () -> new TakxModuleManager(IPluginModuleManager.class, null));
        assertTrue(e.missing().contains("CDI bean"), e.missing());

        final Object moved = Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{dev.atakreactive.takx.runtime.fakemm2.IPluginModuleManager.class}, (p, m, a) -> null);
        e = assertThrows(TakxPlugins.InternalsMissingException.class,
                () -> new TakxModuleManager(dev.atakreactive.takx.runtime.fakemm2.IPluginModuleManager.class, moved));
        assertEquals("IPluginModuleManager.loadPluginJars(List)", e.missing());

        e = assertThrows(TakxPlugins.InternalsMissingException.class,
                () -> new TakxModuleManager(IPluginModuleManager.class, "not a manager"));
        assertTrue(e.missing().contains("java.lang.String"), e.missing());
    }

    @Test
    void aDeploymentWithoutItsJarMethodFailsClosed()
    {
        final Object manager = Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{dev.atakreactive.takx.runtime.fakemm3.IPluginModuleManager.class},
                (p, m, a) -> m.getName().equals("getAllKnownDeployments") ? List.of(new Object()) : null);
        final TakxModuleManager m = new TakxModuleManager(dev.atakreactive.takx.runtime.fakemm3.IPluginModuleManager.class,
                manager);
        final TakxPlugins.InternalsMissingException e = assertThrows(TakxPlugins.InternalsMissingException.class,
                m::deployedJars);
        assertEquals("the deployment's getJarPhysicalFile()", e.missing());
    }
}
