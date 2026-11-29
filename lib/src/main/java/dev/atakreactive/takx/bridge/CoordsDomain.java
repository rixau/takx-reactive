package dev.atakreactive.takx.bridge;

import gov.takx.api.coordinatesystem.CoordinateSystem;
import gov.takx.api.preferences.IPreferenceMonitor;
import gov.takx.api.preferences.IUserPreferenceManager;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * TAKX's coordinate display format: the implementation behind {@link CoordsBridge} (spec/contract/coords.yaml,
 * BHV-GE-29), owned by #45. Conversions are pure TypeScript (docs/decisions/28-coordinates-in-typescript.md).
 * <p>
 * {@link #getCoordinateFormat} is a read: on the EDT it opens a monitor on TAKX's coordinate system preference
 * ({@code IUserPreferenceManager.newCoordinateSystemMonitor}), takes its current value and disposes it, so the bridge
 * keeps no preference listener. TAKX 5.8's {@code CoordinateSystem} has no UTM, so {@code 'utm'} never occurs on 5.8;
 * anything unknown, unset or unreadable is {@code 'dd'} (docs/decisions/45-location-camera-coords.md).
 */
final class CoordsDomain
{
    /** Nothing pending: #45 implemented the domain. */
    static final Pending PENDING = Pending.NONE;
    /** Events this domain emits. */
    static final List<String> EVENTS = List.of();
    /** The answer when TAKX can't say (SDK and ATAK default). */
    static final String FALLBACK = "dd";

    private static final Consumer<CoordinateSystem> IGNORE_CHANGES = new IgnoreChanges();

    private final BridgeContext ctx;

    CoordsDomain(BridgeContext ctx)
    {
        this.ctx = ctx;
    }

    String getCoordinateFormat()
    {
        return ctx.calls.read("getCoordinateFormat", this::readFormat, FALLBACK);
    }

    /** EDT. */
    private String readFormat()
    {
        final Optional<IUserPreferenceManager> prefs = ctx.services.find(IUserPreferenceManager.class);
        if (prefs.isEmpty()) return FALLBACK;
        final IPreferenceMonitor<CoordinateSystem> monitor = prefs.get().newCoordinateSystemMonitor(IGNORE_CHANGES);
        if (monitor == null) return FALLBACK;
        try
        {
            return format(monitor.getCurrentValue());
        } finally
        {
            monitor.dispose();
        }
    }

    /**
     * TAKX's coordinate system as the SDK's format name. By constant name, so a TAKX that adds a constant (a future
     * {@code UTM}) compiles and runs against this bridge; an unknown one is {@code 'dd'}.
     */
    static String format(CoordinateSystem cs)
    {
        if (cs == null) return FALLBACK;
        return switch (cs.name())
        {
            case "DM_DEGREES" -> "dm";
            case "DMS_DEGREES" -> "dms";
            case "MGRS" -> "mgrs";
            case "UTM" -> "utm";
            default -> FALLBACK;
        };
    }

    /** The monitor's change handler: the bridge reads the current value only. A named class (Jandex). */
    static final class IgnoreChanges implements Consumer<CoordinateSystem>
    {
        @Override
        public void accept(CoordinateSystem cs)
        {
        }
    }
}
