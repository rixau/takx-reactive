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
        assertSame(IPluginModuleManager.class, TakxModuleManager.findType(packages("java.lang", FAKE), LOADERS));
    }

    @Test
    void listsThePackagesALoaderHasDefined()
    {
        assertTrue(IPluginModuleManager.class.getName().startsWith(FAKE)); // loads it, defining its package
        assertTrue(TakxModuleManager.packagesOf(LOADERS).contains(FAKE));
        assertTrue(TakxModuleManager.packagesOf(Arrays.asList(null, null)).isEmpty());
    }

    @Test
    void anEnvironmentLoaderThatCantSeeItFallsThroughToTheWindowsLoader() throws Exception
    {
        // TAKX 5.8.0 injects a proxy whose loader can't see the interface; TAKX's main frame's loader can (#228)
        try (java.net.URLClassLoader blind = new java.net.URLClassLoader(new java.net.URL[0], null))
        {
            final ClassLoader frame = TakxModuleManagerTest.class.getClassLoader();
            final List<ClassLoader> loaders = TakxModuleManager.candidateLoaders(blind, List.of(frame), null, null, null);
            assertEquals(List.of(blind, frame), loaders);
            assertThrows(ClassNotFoundException.class,
                    () -> Class.forName(IPluginModuleManager.class.getName(), false, blind));
            assertSame(IPluginModuleManager.class, TakxModuleManager.findType(packages(FAKE), loaders));
            assertThrows(TakxPlugins.InternalsMissingException.class,
                    () -> TakxModuleManager.findType(packages(FAKE), List.of(blind)));
        }
    }

    @Test
    void candidateLoadersKeepOrderAndDropNullsAndRepeats()
    {
        final ClassLoader a = new java.net.URLClassLoader(new java.net.URL[0], null);
        final ClassLoader b = new java.net.URLClassLoader(new java.net.URL[0], null);
        final ClassLoader c = new java.net.URLClassLoader(new java.net.URL[0], null);
        assertEquals(List.of(a, b, c), TakxModuleManager.candidateLoaders(a, Arrays.asList(b, null, a), null, c, b));
        assertTrue(TakxModuleManager.candidateLoaders(null, List.of(), null, null, null).isEmpty());
    }

    @Test
    void anInterfaceWithoutTheMethodsIsNotIt()
    {
        assertFalse(TakxModuleManager.isModuleManagerType(dev.atakreactive.takx.runtime.fakemm2.IPluginModuleManager.class));
        final TakxPlugins.InternalsMissingException e = assertThrows(TakxPlugins.InternalsMissingException.class,
                () -> TakxModuleManager.findType(packages(FAKE_MOVED, "java.util"), LOADERS));
        assertTrue(e.missing().contains("IPluginModuleManager"), e.missing());
        assertTrue(e.getMessage().startsWith("TAKX's plugin internals moved: missing "), e.getMessage());
    }

    @Test
    void noPackageWithItFailsClosed()
    {
        assertThrows(TakxPlugins.InternalsMissingException.class,
                () -> TakxModuleManager.findType(packages("java.lang", "java.util"), LOADERS));
    }

    @Test
    void twoCandidatesAreNeverGuessedBetween()
    {
        final TakxPlugins.InternalsMissingException e = assertThrows(TakxPlugins.InternalsMissingException.class,
                () -> TakxModuleManager.findType(packages(FAKE, FAKE_OTHER), LOADERS));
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
