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
 * ({@value #SIMPLE_NAME}) among the packages TAKX's client module has defined, loaded through TAKX's own
 * loaders (the {@code IProgramEnvironment} bean's, then TAKX's client module's windows', since TAKX 5.8.0 injects a
 * proxy whose loader can't see it), then the plugin's and the thread's context loader, and accepted only if one of
 * TAKX's own loaders defined it and accepted only if it is an interface with the three methods used here. The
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

    /** How TAKX's client module's loader describes itself (JBoss Modules, TAKX 5.8.0); plugin modules come from TAKX's
     * plugin module loader instead, so their loaders say so. Only part of the rule: any loader can say this
     * ({@link #isTakxClientLoader}). */
    static final String TAKX_CLIENT_LOADER = "Module \"takx-client\" from ApplicationModuleLoader";

    /**
     * The module loader object that made {@code l}'s module ({@code l.getModule().getModuleLoader()}, by reflection, so
     * nothing here names the module system's types), or null if {@code l} has no such module.
     */
    static Object moduleLoaderOf(ClassLoader l)
    {
        if (l == null) return null;
        try
        {
            final Object module = l.getClass().getMethod("getModule").invoke(l);
            if (module == null) return null;
            return module.getClass().getMethod("getModuleLoader").invoke(module);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e)
        {
            return null;
        }
    }

    /**
     * True if {@code l} is TAKX's client module's own loader. {@code api} is the loader of a public TAKX API type (one of
     * TAKX's own modules). All three must hold (#248):
     * <ul>
     * <li>{@code l} is of exactly {@code api}'s class (a plugin-made loader, a subclass included, is another class);</li>
     * <li>{@code l}'s module was made by the same module loader <em>object</em> as {@code api}'s (compared by identity).
     * A plugin can make another module loader of TAKX's own class, through public API, and have it load a second
     * {@code takx-client}; that module loader is another object. A plugin's own module comes from TAKX's plugin module
     * loader, also another object. TAKX's module loader returns its one {@code takx-client} for that name;</li>
     * <li>{@code l} describes itself as {@link #TAKX_CLIENT_LOADER}.</li>
     * </ul>
     * Not a sandbox: plugins share one JVM, and a plugin using {@code setAccessible} on the module system's internals can
     * still get past it; the lookup then fails closed (two candidates) rather than picking the look-alike, as long as
     * TAKX's own loader is found too. A null {@code api}, or one without a module, accepts nothing.
     */
    static boolean isTakxClientLoader(ClassLoader l, ClassLoader api)
    {
        if (l == null || api == null || l.getClass() != api.getClass()) return false;
        final Object takxModuleLoader = moduleLoaderOf(api);
        if (takxModuleLoader == null || moduleLoaderOf(l) != takxModuleLoader) return false;
        try
        {
            return String.valueOf(l).endsWith(TAKX_CLIENT_LOADER);
        } catch (RuntimeException | LinkageError e)
        {
            return false;
        }
    }

    /**
     * TAKX's own loaders, the only ones whose packages are searched and the only ones a found interface may come from:
     * the loader of the {@code IProgramEnvironment} bean (CDI's, so TAKX's), and the loaders of open windows that are
     * TAKX's client module's ({@link #isTakxClientLoader} against {@code api}, the loader of a public TAKX API type;
     * TAKX's main frame is there, and it is what works when the environment is a proxy whose loader can't see the
     * interface). Never a plugin's: a plugin's window (even one whose loader claims TAKX's name or class), the caller,
     * the context loader and the runtime are not in it. No nulls or repeats.
     */
    static List<ClassLoader> takxLoaders(ClassLoader env, List<ClassLoader> frames, ClassLoader api)
    {
        final Set<ClassLoader> out = new LinkedHashSet<>();
        if (env != null) out.add(env);
        for (ClassLoader f : frames) if (isTakxClientLoader(f, api)) out.add(f);
        return new ArrayList<>(out);
    }

    /**
     * Finds the module manager interface: for each package one of TAKX's own loaders ({@code takx}) has defined, tries
     * {@code <package>.}{@value #SIMPLE_NAME} through those loaders and then {@code others} (the plugin's, the context
     * loader), and keeps what {@link #isModuleManagerType} accepts and was defined by one of TAKX's own loaders. A
     * look-alike in a plugin's loader is never searched or accepted. Exactly one distinct class must be found; none or
     * several fail closed.
     */
    static Class<?> findType(List<ClassLoader> takx, List<ClassLoader> others)
    {
        return findType(packagesOf(takx), takx, others);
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

    /** {@link #findType(List, List)} over the given packages. */
    static Class<?> findType(Set<String> packages, List<ClassLoader> takx, List<ClassLoader> others)
    {
        final List<ClassLoader> loaders = new ArrayList<>(takx);
        for (ClassLoader l : others) if (l != null && !loaders.contains(l)) loaders.add(l);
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
                    if (isModuleManagerType(c) && takx.contains(c.getClassLoader()))
                    {
                        if (found.add(c))
                        {
                            ReactiveRuntime.log.info("[takx-reactive] TakxPlugins: found {} through loader #{} ({}), "
                                    + "defined by {}", SIMPLE_NAME, loaders.indexOf(l), l, c.getClassLoader());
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
