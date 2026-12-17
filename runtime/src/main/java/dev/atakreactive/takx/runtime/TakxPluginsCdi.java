package dev.atakreactive.takx.runtime;

import gov.takx.api.configuration.IProgramEnvironment;
import gov.takx.api.plugin.app.IAppPluginManager;
import gov.takx.api.plugin.app.IImmutableAppInstance;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.CDI;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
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
     * Looks TAKX's services up. The module manager interface is loaded from TAKX's client module (the
     * {@code IProgramEnvironment} bean's class loader), then {@code callerLoader}, then the thread's context loader.
     * Fails closed with {@link TakxPlugins.InternalsMissingException}.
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
                    + "CDI; looking in the other class loaders", e);
        }
        final List<ClassLoader> loaders = Arrays.asList(
                env == null ? null : env.getClass().getClassLoader(),
                callerLoader,
                Thread.currentThread().getContextClassLoader(),
                TakxPluginsCdi.class.getClassLoader());
        final Class<?> type = TakxModuleManager.findType(loaders);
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
