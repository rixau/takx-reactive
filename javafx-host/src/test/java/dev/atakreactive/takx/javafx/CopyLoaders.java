package dev.atakreactive.takx.javafx;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.ref.WeakReference;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Runtime copies for the tests (#302): each copy is {@code copy.RuntimeCopy} defined by its own class loader, child
 * first, over the test's loader, which holds the host and JavaFX once. That is the shape TAKX gives two plugins that
 * each bundle a runtime and both depend on the one host plugin.
 */
final class CopyLoaders
{
    static final String COPY_PACKAGE = "dev.atakreactive.takx.javafx.copy.";

    private CopyLoaders()
    {
    }

    /** Defines {@link #COPY_PACKAGE} itself; everything else (the host, JavaFX, the JDK) comes from the parent. */
    static final class CopyLoader extends ClassLoader
    {
        CopyLoader(String name)
        {
            super(name, CopyLoaders.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException
        {
            if (!name.startsWith(COPY_PACKAGE)) return super.loadClass(name, resolve);
            synchronized (getClassLoadingLock(name))
            {
                Class<?> c = findLoadedClass(name);
                if (c == null)
                {
                    try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class"))
                    {
                        if (in == null) throw new ClassNotFoundException(name);
                        final byte[] b = in.readAllBytes();
                        c = defineClass(name, b, 0, b.length);
                    } catch (IOException e)
                    {
                        throw new UncheckedIOException(e);
                    }
                }
                if (resolve) resolveClass(c);
                return c;
            }
        }
    }

    /** A new runtime copy in a class loader of its own. */
    static CopyProbe newCopy(String name)
    {
        try
        {
            final CopyLoader loader = new CopyLoader(name);
            final Class<?> c = loader.loadClass(COPY_PACKAGE + "RuntimeCopy");
            final CopyProbe copy = (CopyProbe) c.getDeclaredConstructor().newInstance();
            // The shape under test: a copy of its own, the host shared.
            assertSame(loader, copy.getClass().getClassLoader());
            assertSame(TakxJavaFx.class, Class.forName(TakxJavaFx.class.getName(), false, loader));
            return copy;
        } catch (ReflectiveOperationException e)
        {
            throw new IllegalStateException(e);
        }
    }

    static void assertDifferentCopies(CopyProbe a, CopyProbe b)
    {
        assertNotSame(a.getClass(), b.getClass());
        assertNotSame(a.getClass().getClassLoader(), b.getClass().getClassLoader());
    }

    /** A weak reference to {@code copy}'s class loader, for {@link #awaitCollected}. */
    static WeakReference<ClassLoader> loaderOf(CopyProbe copy)
    {
        return new WeakReference<>(copy.getClass().getClassLoader());
    }

    /** GCs until {@code ref} is cleared; fails after about 20 s (something still holds the copy's loader). */
    static void awaitCollected(WeakReference<?> ref, String what) throws InterruptedException
    {
        for (int i = 0; i < 200; i++)
        {
            System.gc();
            if (ref.get() == null) return;
            byte[] pressure = new byte[1 << 20]; // nudge the collector
            pressure[0] = 1;
            Thread.sleep(100);
        }
        fail(what + " was never garbage collected: the host (or the test) still holds it");
    }
}
