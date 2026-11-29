package dev.atakreactive.takx.bridge;

import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.CDI;

/**
 * {@link TakxServices.Lookup} through TAKX's CDI container ({@code CDI.current()}), the way TAKX injects services
 * into an app plugin's constructor. Its own class so nothing else in the bridge needs the CDI API on the class path
 * (unit tests don't have it).
 */
final class CdiLookup implements TakxServices.Lookup
{
    @Override
    public Object find(Class<?> type)
    {
        final Instance<?> i = CDI.current().select(type);
        return i.isResolvable() ? i.get() : null;
    }
}
