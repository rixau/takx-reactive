package dev.atakreactive.takx.bridge;

import gov.takx.api.coordinatesystem.CoordinateSystem;
import gov.takx.api.preferences.IPreferenceMonitor;
import gov.takx.api.preferences.IUserPreferenceManager;

import javax.swing.SwingUtilities;
import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fake TAKX for #45's JUnit: a {@link LocationTakx} with a self marker (position, {@code Location} listeners), a
 * location provider's fix and a map camera, plus the coordinate system preference ({@link #preferences}). Everything
 * is live: tests change it and move the marker as TAKX's location tracker would.
 */
final class FakeLocation implements LocationTakx
{
    /** Null: TAKX has no self marker (yet). */
    volatile Marker marker = new Marker();
    /** The active provider's fix; null when it has none. */
    volatile Fix providerFix;
    /** The primary globe's centre; null without one. */
    volatile Fix center;
    final List<double[]> flights = new CopyOnWriteArrayList<>();
    /** The primary globe's view: TAK's 45 degree field of view, 900 px tall; null without a globe. */
    volatile View view = new View(45, 900);
    /** The coordinate system preference; null when unset. */
    volatile CoordinateSystem coordinateSystem;
    final AtomicInteger monitorsOpen = new AtomicInteger();

    /** A fake self marker; {@code fix} null is TAKX's blank (invalid) point. */
    static final class Marker
    {
        volatile Fix fix;
        final List<PropertyChangeListener> listeners = new CopyOnWriteArrayList<>();

        /** Moves the marker as TAKX's location tracker does: set the point, then fire {@code Location}. */
        void move(Fix to)
        {
            final Fix old = fix;
            fix = to;
            for (PropertyChangeListener l : listeners) l.propertyChange(new PropertyChangeEvent(this, "Location", old, to));
        }
    }

    private static void edtOnly(String what)
    {
        if (!SwingUtilities.isEventDispatchThread()) throw new AssertionError(what + " off the EDT");
    }

    @Override
    public Object selfMarker()
    {
        edtOnly("selfMarker");
        return marker;
    }

    @Override
    public Fix markerFix(Object m)
    {
        edtOnly("markerFix");
        return m == null ? null : ((Marker) m).fix;
    }

    @Override
    public Fix providerFix()
    {
        edtOnly("providerFix");
        return providerFix;
    }

    @Override
    public void listen(Object m, PropertyChangeListener l)
    {
        edtOnly("listen");
        ((Marker) m).listeners.add(l);
    }

    @Override
    public void unlisten(Object m, PropertyChangeListener l)
    {
        edtOnly("unlisten");
        ((Marker) m).listeners.remove(l);
    }

    @Override
    public Fix mapCenter()
    {
        edtOnly("mapCenter");
        return center;
    }

    @Override
    public View view()
    {
        edtOnly("view");
        return view;
    }

    @Override
    public void flyTo(double lat, double lng, double range)
    {
        edtOnly("flyTo");
        flights.add(new double[] {lat, lng, range});
        center = Fix.at(lat, lng);
    }

    /** TAKX's user preferences: {@code newCoordinateSystemMonitor} only, counting monitors not yet disposed. */
    final IUserPreferenceManager preferences = (IUserPreferenceManager) Proxy.newProxyInstance(
            IUserPreferenceManager.class.getClassLoader(), new Class<?>[] {IUserPreferenceManager.class},
            (proxy, m, args) -> {
                if (!m.getName().equals("newCoordinateSystemMonitor")) throw new UnsupportedOperationException(m.getName());
                edtOnly("newCoordinateSystemMonitor");
                monitorsOpen.incrementAndGet();
                final CoordinateSystem now = coordinateSystem;
                return Proxy.newProxyInstance(IPreferenceMonitor.class.getClassLoader(), new Class<?>[] {IPreferenceMonitor.class},
                        (p2, m2, a2) -> switch (m2.getName())
                        {
                            case "getCurrentValue" -> now;
                            case "dispose" -> {
                                monitorsOpen.decrementAndGet();
                                yield null;
                            }
                            default -> throw new UnsupportedOperationException(m2.getName());
                        });
            });

    /** The services map for {@link TakxServices#withFakes} (coords). */
    Map<Class<?>, Object> services()
    {
        return Map.of(IUserPreferenceManager.class, preferences);
    }
}
