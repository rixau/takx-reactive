package dev.atakreactive.takx.runtime;

import gov.takx.api.configuration.IProgramEnvironment;
import gov.takx.api.plugin.app.IAppPluginManager;
import gov.takx.api.plugin.app.IImmutableAppInstance;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.CDI;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The real {@link TakxPluginsHost} (#229): TAKX's plugin module manager through CDI ({@code CDI.current().select(type)},
 * {@code isResolvable()}), the way TAKX's own drag-and-drop import has it injected, and TAKX's app manager (public API)
 * to tell whether a loaded app plugin was started. Its own class so that nothing else in {@link TakxPlugins} needs
 * the CDI or TAKX API on the class path (the unit tests have neither). Only ever touched on the EDT.
 */
final class TakxPluginsCdi implements TakxPluginsHost
{
    private final TakxModuleManager manager;
    private final IAppPluginManager apps;

    private TakxPluginsCdi(TakxModuleManager manager, IAppPluginManager apps)
    {
        this.manager = manager;
        this.apps = apps;
    }

    /**
     * Looks TAKX's services up. The module manager interface is searched for only in TAKX's own loaders
     * ({@link TakxModuleManager#takxLoaders}), loaded through them and then {@code callerLoader} and the thread's context
     * loader, and accepted only if TAKX's own loader defined it. Fails closed with {@link TakxPlugins.InternalsMissingException}.
     */
    static TakxPluginsHost create(ClassLoader callerLoader)
    {
        final CDI<Object> cdi;
        try
        {
            cdi = CDI.current();
        } catch (RuntimeException | LinkageError e)
        {
            throw new TakxPlugins.InternalsMissingException("TAKX's CDI container (CDI.current())", e);
        }
        IProgramEnvironment env = null;
        try
        {
            env = find(cdi, IProgramEnvironment.class);
        } catch (RuntimeException | LinkageError e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] TakxPlugins: TAKX's IProgramEnvironment isn't reachable through "
                    + "CDI; looking in the loaders of TAKX's own windows", e);
        }
        // TAKX injects a proxy for IProgramEnvironment whose loader may not see the interface (#228's finding), so the
        // loaders of TAKX's own windows (its main frame's class is in TAKX's client module) are searched too. Only
        // TAKX's own loaders are searched (TakxModuleManager.takxLoaders): never a plugin's window, the caller's or the
        // runtime's.
        final List<ClassLoader> frames = new ArrayList<>();
        try
        {
            for (java.awt.Frame f : java.awt.Frame.getFrames()) frames.add(f.getClass().getClassLoader());
        } catch (RuntimeException | LinkageError e)
        {
            // no windows (headless): only the environment's loader
        }
        // A window's loader counts as TAKX's only if it is of the class TAKX's own modules are loaded with (that of the
        // loader of TAKX's public API, compared by identity) and names TAKX's client module (#248).
        Class<?> takxLoaderClass = null;
        try
        {
            final ClassLoader api = IProgramEnvironment.class.getClassLoader();
            if (api != null) takxLoaderClass = api.getClass();
        } catch (RuntimeException | LinkageError e)
        {
            // no class to compare with: no window counts
        }
        final Class<?> type = TakxModuleManager.findType(
                TakxModuleManager.takxLoaders(env == null ? null : env.getClass().getClassLoader(), frames,
                        takxLoaderClass),
                java.util.Arrays.asList(callerLoader, Thread.currentThread().getContextClassLoader()));
        final Object instance;
        try
        {
            instance = find(cdi, type);
        } catch (RuntimeException | LinkageError e)
        {
            throw new TakxPlugins.InternalsMissingException("the CDI bean " + TakxModuleManager.SIMPLE_NAME, e);
        }
        final TakxModuleManager m = new TakxModuleManager(type, instance);
        IAppPluginManager a = null;
        try
        {
            a = find(cdi, IAppPluginManager.class);
        } catch (RuntimeException | LinkageError e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] TakxPlugins: TAKX's app manager isn't reachable; a load reports "
                    + "LOADED without saying whether an app plugin was started", e);
        }
        return new TakxPluginsCdi(m, a);
    }

    @SuppressWarnings("unchecked")
    private static <T> T find(CDI<Object> cdi, Class<T> type)
    {
        final Instance<?> i = cdi.select(type);
        return i.isResolvable() ? (T) i.get() : null;
    }

    @Override
    public List<File> deployedJars()
    {
        return manager.deployedJars();
    }

    @Override
    public Optional<File> deploymentJarFor(ClassLoader loader)
    {
        return manager.deploymentJarFor(loader);
    }

    @Override
    public void loadPluginJars(List<File> jars)
    {
        manager.loadPluginJars(jars);
    }

    @Override
    public List<App> apps()
    {
        if (apps == null) return null;
        try
        {
            final List<App> out = new ArrayList<>();
            for (IImmutableAppInstance a : apps.getApps())
            {
                out.add(new App(a.getName(), a.getFamily(), a.getType(), a.getVersion(), a.isRunning()));
            }
            return out;
        } catch (RuntimeException | LinkageError e)
        {
            ReactiveRuntime.log.warn("[takx-reactive] TakxPlugins: TAKX's app list is unreadable", e);
            return null;
        }
    }
}
