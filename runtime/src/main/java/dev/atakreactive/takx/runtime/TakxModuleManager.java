package dev.atakreactive.takx.runtime;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * TAKX's plugin module manager, by reflection (#229, #153). TAKX doesn't export the package that holds it to plugin
 * modules and it isn't in the jars plugins compile against, so the interface is found by its simple name
 * ({@value #SIMPLE_NAME}) among the packages TAKX's client module has defined, loaded through TAKX's client
 * module's class loader (the loader of the {@code IProgramEnvironment} TAKX injects, then of TAKX's main window, since
 * TAKX 5.8.0 injects a proxy whose loader can't see it), then the plugin's, then the thread's context loader, and accepted only if it is an interface with the three methods used here. The
 * package isn't written here: it names a TAKX internal (#112).
 * <p>
 * Anything missing fails closed with {@link TakxPlugins.InternalsMissingException} naming what is missing.
 */
final class TakxModuleManager
{
    static final String SIMPLE_NAME = "IPluginModuleManager";
    static final String LOAD = "loadPluginJars(List)";
    static final String KNOWN = "getAllKnownDeployments()";
    static final String FIND = "findDeploymentForClassLoader(ClassLoader)";
    static final String JAR_FILE = "getJarPhysicalFile()";

    private final Object manager;
    private final Method load;
    private final Method known;
    private final Method find;

    /** {@code manager} is the CDI instance of {@code type}. Resolves the methods now; any missing one fails closed. */
    TakxModuleManager(Class<?> type, Object manager)
    {
        if (manager == null) throw new TakxPlugins.InternalsMissingException("the CDI bean " + SIMPLE_NAME);
        if (!type.isInstance(manager))
        {
            throw new TakxPlugins.InternalsMissingException("a " + SIMPLE_NAME + " instance (CDI gave a "
                    + manager.getClass().getName() + ")");
        }
        this.manager = manager;
        this.load = method(type, "loadPluginJars", LOAD, List.class);
        this.known = method(type, "getAllKnownDeployments", KNOWN);
        this.find = method(type, "findDeploymentForClassLoader", FIND, ClassLoader.class);
    }

    private static Method method(Class<?> type, String name, String what, Class<?>... params)
    {
        try
        {
            return type.getMethod(name, params);
        } catch (NoSuchMethodException | SecurityException | LinkageError e)
        {
            throw new TakxPlugins.InternalsMissingException(SIMPLE_NAME + "." + what, e);
        }
    }

    /** True if {@code c} looks like TAKX's module manager: an interface with the methods this class calls. */
    static boolean isModuleManagerType(Class<?> c)
    {
        if (c == null || !c.isInterface() || !SIMPLE_NAME.equals(c.getSimpleName())) return false;
        try
        {
            c.getMethod("loadPluginJars", List.class);
            c.getMethod("getAllKnownDeployments");
            c.getMethod("findDeploymentForClassLoader", ClassLoader.class);
            return true;
        } catch (NoSuchMethodException | SecurityException | LinkageError e)
        {
            return false;
        }
    }

    /**
     * Finds the module manager interface: for each package any of {@code loaders} has defined, tries
     * {@code <package>.}{@value #SIMPLE_NAME} through each loader in order, and keeps what
     * {@link #isModuleManagerType} accepts. Exactly one distinct class must be found; none or several fail closed.
     */
    static Class<?> findType(List<ClassLoader> loaders)
    {
        return findType(packagesOf(loaders), loaders);
    }

    /**
     * The loaders to look in, in order, without nulls or repeats: the injected {@code IProgramEnvironment}'s, the loaders
     * of TAKX's open windows' classes (TAKX's main frame is in its client module: this is what works when the
     * environment is a proxy whose loader can't see the interface), the calling plugin's, the thread's context loader,
     * and the runtime's.
     */
    static List<ClassLoader> candidateLoaders(ClassLoader env, List<ClassLoader> frames, ClassLoader caller,
                                              ClassLoader context, ClassLoader runtime)
    {
        final Set<ClassLoader> out = new LinkedHashSet<>();
        if (env != null) out.add(env);
        for (ClassLoader f : frames) if (f != null) out.add(f);
        if (caller != null) out.add(caller);
        if (context != null) out.add(context);
        if (runtime != null) out.add(runtime);
        return new ArrayList<>(out);
    }

    /** Every package the loaders have defined so far, in order. */
    static Set<String> packagesOf(List<ClassLoader> loaders)
    {
        final Set<String> packages = new LinkedHashSet<>();
        for (ClassLoader l : loaders)
        {
            if (l == null) continue;
            try
            {
                for (Package p : l.getDefinedPackages()) packages.add(p.getName());
            } catch (RuntimeException | LinkageError e)
            {
                // a loader that can't list its packages adds none
            }
        }
        return packages;
    }

    /** {@link #findType(List)} over the given packages. */
    static Class<?> findType(Set<String> packages, List<ClassLoader> loaders)
    {
        final Set<Class<?>> found = new LinkedHashSet<>();
        for (String p : packages)
        {
            final String name = p.isEmpty() ? SIMPLE_NAME : p + "." + SIMPLE_NAME;
            for (ClassLoader l : loaders)
            {
                if (l == null) continue;
                try
                {
                    final Class<?> c = Class.forName(name, false, l);
                    if (isModuleManagerType(c))
                    {
                        if (found.add(c))
                        {
                            ReactiveRuntime.log.info("[takx-reactive] TakxPlugins: found {} through loader #{} ({})",
                                    SIMPLE_NAME, loaders.indexOf(l), l);
                        }
                        break;
                    }
                } catch (ClassNotFoundException | LinkageError | RuntimeException e)
                {
                    // not in this loader
                }
            }
        }
        if (found.size() == 1) return found.iterator().next();
        if (found.isEmpty())
        {
            throw new TakxPlugins.InternalsMissingException("TAKX's " + SIMPLE_NAME + " interface (no package of "
                    + "TAKX's client module has one with " + LOAD + ", " + KNOWN + " and " + FIND + ")");
        }
        throw new TakxPlugins.InternalsMissingException("one " + SIMPLE_NAME + " interface (found " + found.size()
                + " candidates, refusing to guess)");
    }

    /** {@code loadPluginJars(jars)}. TAKX's own exceptions are rethrown unwrapped. */
    void loadPluginJars(List<File> jars)
    {
        invoke(load, LOAD, jars);
    }

    /** The jar of every known deployment; a deployment without a physical jar is skipped. */
    List<File> deployedJars()
    {
        final Object r = invoke(known, KNOWN);
        if (!(r instanceof List<?> list)) throw new TakxPlugins.InternalsMissingException(KNOWN + " returning a List");
        final List<File> out = new ArrayList<>();
        for (Object d : list)
        {
            final File f = jarOf(d);
            if (f != null) out.add(f);
        }
        return out;
    }

    /** The jar of the deployment for {@code loader}, if TAKX has one. */
    Optional<File> deploymentJarFor(ClassLoader loader)
    {
        final Object r = invoke(find, FIND, loader);
        if (r == null) return Optional.empty();
        if (!(r instanceof Optional<?> o)) throw new TakxPlugins.InternalsMissingException(FIND + " returning an Optional");
        return o.map(TakxModuleManager::jarOf);
    }

    private static File jarOf(Object deployment)
    {
        if (deployment == null) return null;
        final Method m;
        try
        {
            m = deployment.getClass().getMethod("getJarPhysicalFile");
        } catch (NoSuchMethodException | SecurityException | LinkageError e)
        {
            throw new TakxPlugins.InternalsMissingException("the deployment's " + JAR_FILE, e);
        }
        final Object f = invokeOn(m, deployment, JAR_FILE);
        return f instanceof File file ? file : null;
    }

    private Object invoke(Method m, String what, Object... args)
    {
        return invokeOn(m, manager, what, args);
    }

    private static Object invokeOn(Method m, Object target, String what, Object... args)
    {
        try
        {
            return m.invoke(target, args);
        } catch (InvocationTargetException e)
        {
            final Throwable c = e.getCause();
            if (c instanceof RuntimeException re) throw re;
            if (c instanceof Error err) throw err;
            throw new IllegalStateException(SIMPLE_NAME + "." + what + " failed", c);
        } catch (IllegalAccessException | IllegalArgumentException e)
        {
            throw new TakxPlugins.InternalsMissingException("access to " + what, e);
        }
    }
}
