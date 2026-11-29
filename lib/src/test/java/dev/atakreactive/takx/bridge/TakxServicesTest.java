package dev.atakreactive.takx.bridge;

import gov.takx.api.configuration.IProgramEnvironment;
import gov.takx.api.mapobject.IMapObjectManager;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The one context for TAKX services: EDT only, cached, fakes for tests. */
class TakxServicesTest
{
    @Test
    void servicesResolveOnTheEdtOnceAndAreCached() throws Exception
    {
        final IMapObjectManager manager = fake(IMapObjectManager.class);
        final AtomicInteger lookups = new AtomicInteger();
        final TakxServices s = new TakxServices(null, type -> {
            lookups.incrementAndGet();
            return type == IMapObjectManager.class ? manager : null;
        });
        assertSame(manager, Edt.call(() -> s.get(IMapObjectManager.class)));
        assertSame(manager, Edt.call(() -> s.get(IMapObjectManager.class)));
        assertEquals(1, lookups.get());
        assertTrue(Edt.call(() -> s.find(Runnable.class).isEmpty()));
        assertThrows(TakxServices.Unavailable.class, () -> {
            try
            {
                Edt.call(() -> s.get(Runnable.class));
            } catch (java.util.concurrent.ExecutionException e)
            {
                throw e.getCause();
            }
        });
    }

    @Test
    void offTheEdtIsRefused()
    {
        final TakxServices s = TakxServices.withFakes(null, Map.of());
        assertThrows(IllegalStateException.class, () -> s.find(IMapObjectManager.class));
    }

    @Test
    void theProgramEnvironmentIsAService() throws Exception
    {
        final IProgramEnvironment env = fake(IProgramEnvironment.class);
        final TakxServices s = TakxServices.withFakes(env, Map.of());
        assertSame(env, s.env());
        assertSame(env, Edt.call(() -> s.get(IProgramEnvironment.class)));
    }

    @Test
    void aFailingLookupIsUnavailable() throws Exception
    {
        final TakxServices s = new TakxServices(null, type -> {
            throw new IllegalStateException("no CDI container");
        });
        assertTrue(Edt.call(() -> {
            try
            {
                s.find(IMapObjectManager.class);
                return false;
            } catch (TakxServices.Unavailable e)
            {
                return e.getMessage().contains("no CDI container");
            }
        }));
    }

    static <T> T fake(Class<T> type)
    {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (p, m, a) -> {
            throw new UnsupportedOperationException(m.getName());
        }));
    }
}
