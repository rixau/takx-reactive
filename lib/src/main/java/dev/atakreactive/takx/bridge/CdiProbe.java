package dev.atakreactive.takx.bridge;

import gov.takx.api.mapobject.IMapObjectManager;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Logs once per bridge class loader whether {@link TakxServices} reaches TAKX's services through CDI, resolving
 * {@link IMapObjectManager} (the first service Phase 3 needs) on the EDT after the first panel is attached. Only a log
 * line: it lets a TAKX session show the lookup works before a domain depends on it.
 */
final class CdiProbe
{
    private static final AtomicBoolean done = new AtomicBoolean();

    private CdiProbe()
    {
    }

    static void once(BridgeContext ctx)
    {
        if (!done.compareAndSet(false, true)) return;
        ctx.calls.queue("TAKX services probe", () -> {
            try
            {
                final boolean ok = ctx.services.find(IMapObjectManager.class).isPresent();
                TakxBridge.log.info("[takx-reactive] TAKX services: IMapObjectManager {} through CDI",
                        ok ? "resolved" : "NOT resolvable");
            } catch (TakxServices.Unavailable e)
            {
                TakxBridge.log.warn("[takx-reactive] TAKX services: CDI lookup failed: {}", e.getMessage());
            }
        });
    }
}
