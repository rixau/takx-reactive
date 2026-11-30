package dev.atakreactive.takx.example.perf;

import gov.tak.api.maps.MapItem;
import gov.tak.api.maps.coords.GeoPoint;
import gov.takx.api.mapobject.IMapObject;
import gov.takx.api.mapobject.IMapObjectManager;
import gov.takx.api.mapobject.IMapObjectManagerListener;

import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The native control for the Perf harness (#103): the smallest Swing panel that does what the React Perf page's map
 * item list does, so the two can be measured against each other under the same load (atak-reactive's
 * {@code NativeListReceiver}, rixau/atak-reactive#36).
 * <ul>
 * <li><b>Same job:</b> every map item, one row each with the same fields (title, position, type), the latency probe's
 * row first, in a plain {@link JTable}. Docked like the React panel (pinned, right) by {@link PerfSession}.</li>
 * <li><b>Same listener set</b> as the bridge's item stream ({@code MapItemsTakx}): TAKX's
 * {@link IMapObjectManagerListener} for adds and removes, and a {@link PropertyChangeListener} on every item for
 * changes, attached by {@link #start} and removed by {@link #stop}.</li>
 * <li><b>Same batching</b> ({@link NativeBatcher}): each change is read when seen, on the thread TAKX notifies on,
 * folded per uid and flushed on the EDT after a 100 ms debounce or a 300 ms deadline.</li>
 * </ul>
 * Whatever this costs is what a native panel with the same design pays; the difference to the React panel is the
 * WebView. The latency probe: the renderer reports when it paints a new {@code LAT-<ms>} title
 * ({@link ProbeListener}), with when TAKX notified the listener and when the batch flushed.
 */
public final class NativePerfPanel extends JPanel
{
    /** One latency sample, all wall-clock ms: sent, first seen by the listener, flushed to the table, painted. */
    public interface ProbeListener
    {
        void sample(long sentMs, long listenerMs, long flushMs, long paintMs, long batches);
    }

    private final IMapObjectManager manager;
    private final ProbeListener probe;
    private final ManagerRelay managerRelay = new ManagerRelay(this);
    private final ChangeRelay changeRelay = new ChangeRelay(this);
    private final Set<IMapObject> observed = Collections.newSetFromMap(new IdentityHashMap<>());
    private final NativeBatcher batcher = new NativeBatcher(new NativeBatcher.SwingScheduler(), this::flush);
    /** Probe send time -> when the listener first saw it. */
    private final Map<Long, Long> probeSeen = new ConcurrentHashMap<>();
    private final AtomicLong batches = new AtomicLong();
    private volatile boolean listening;

    // EDT only.
    private final Map<String, NativeRow> rows = new LinkedHashMap<>();
    private final List<NativeRow> rowList = new ArrayList<>();
    private final Model model = new Model(this);
    private final JLabel header = new JLabel();
    private long lastFlushedSent;
    private long lastFlushAt;
    private long lastPaintedSent;

    public NativePerfPanel(IMapObjectManager manager, ProbeListener probe)
    {
        super(new BorderLayout());
        this.manager = manager;
        this.probe = probe;
        final JTable table = new JTable(model);
        table.setFillsViewportHeight(true);
        table.getColumnModel().getColumn(0).setCellRenderer(new TitleRenderer(this));
        header.setBorder(javax.swing.BorderFactory.createEmptyBorder(8, 12, 8, 12));
        add(header, BorderLayout.NORTH);
        add(new JScrollPane(table), BorderLayout.CENTER);
        setPreferredSize(new Dimension(420, 600));
        updateHeader();
    }

    /** Attaches the listeners and seeds the rows from TAKX's map. EDT. */
    public void start()
    {
        if (listening || manager == null) return;
        listening = true;
        batcher.reset();
        manager.addMapObjectManagerListener(managerRelay);
        rows.clear();
        for (IMapObject mo : manager.getMapObjects())
        {
            observe(mo);
            final NativeRow r = read(mo);
            rows.put(r.uid(), r);
        }
        // The bridge lists the self marker too when the manager doesn't hold it (MapItemsTakx.items).
        final MapItem self = manager.getSelfMarker();
        if (self != null && !rows.containsKey(self.getUid())) rows.put(self.getUid(), read(self));
        rebuild();
    }

    /** Removes every listener and drops the open batch. EDT. */
    public void stop()
    {
        if (!listening) return;
        listening = false;
        if (manager != null) manager.removeMapObjectManagerListener(managerRelay);
        final List<IMapObject> was;
        synchronized (observed)
        {
            was = new ArrayList<>(observed);
            observed.clear();
        }
        for (IMapObject o : was) o.removePropertyChangeListener(changeRelay);
        batcher.reset();
        probeSeen.clear();
    }

    public boolean listening()
    {
        return listening;
    }

    /** Batches flushed since the panel was made. */
    public long batches()
    {
        return batches.get();
    }

    /** Rows shown. EDT. */
    public int rowCount()
    {
        return rowList.size();
    }

    private void observe(IMapObject mo)
    {
        synchronized (observed)
        {
            if (!observed.add(mo)) return;
        }
        mo.addPropertyChangeListener(changeRelay);
    }

    private void unobserve(IMapObject mo)
    {
        synchronized (observed)
        {
            if (!observed.remove(mo)) return;
        }
        mo.removePropertyChangeListener(changeRelay);
    }

    /** The row's fields, read now (on the thread TAKX notified on). */
    static NativeRow read(MapItem item)
    {
        Double lat = null;
        Double lng = null;
        if (item instanceof IMapObject mo && mo.hasLocation())
        {
            final GeoPoint p = mo.getLocation();
            if (p != null)
            {
                lat = p.getLatitude();
                lng = p.getLongitude();
            }
        }
        final String title = item.getTitle();
        return new NativeRow(item.getUid(), title == null ? item.getUid() : title, item.getCotType(), lat, lng,
                System.currentTimeMillis());
    }

    private void seen(NativeRow r)
    {
        final long sent = r.probeSent();
        if (sent > 0) probeSeen.putIfAbsent(sent, r.seenAtMs());
        batcher.put(r);
    }

    /** EDT (the batcher's Swing timers). */
    private void flush(Map<String, NativeRow> batch)
    {
        if (!listening) return;
        batches.incrementAndGet();
        final long now = System.currentTimeMillis();
        for (Map.Entry<String, NativeRow> e : batch.entrySet())
        {
            if (e.getValue() == null) rows.remove(e.getKey());
            else rows.put(e.getKey(), e.getValue());
            if (e.getValue() != null && e.getValue().probeSent() > lastFlushedSent)
            {
                lastFlushedSent = e.getValue().probeSent();
                lastFlushAt = now;
            }
        }
        rebuild();
    }

    private void rebuild()
    {
        rowList.clear();
        NativeRow probeRow = null;
        for (NativeRow r : rows.values())
        {
            if (probeRow == null && r.probeSent() > 0) probeRow = r;
            else rowList.add(r);
        }
        if (probeRow != null) rowList.add(0, probeRow);
        model.fireTableDataChanged();
        updateHeader();
    }

    private void updateHeader()
    {
        header.setText("Native panel (perf control): " + rowList.size() + " map items");
    }

    /** The renderer painted {@code row}'s title. EDT, during paint. */
    void painted(NativeRow row)
    {
        final long sent = row.probeSent();
        if (sent <= 0 || sent <= lastPaintedSent) return;
        lastPaintedSent = sent;
        final Long seen = probeSeen.remove(sent);
        final long flushed = sent == lastFlushedSent ? lastFlushAt : -1;
        final long b = batches.get();
        if (probe == null) return;
        // "Painted": the end of this paint pass (PaintClock), the same point the React sample ends at; without the
        // clock, now (the renderer runs inside the pass).
        if (!PaintClock.afterThisPass(at -> probe.sample(sent, seen == null ? -1 : seen, flushed, at, b)))
        {
            probe.sample(sent, seen == null ? -1 : seen, flushed, System.currentTimeMillis(), b);
        }
    }

    static String position(NativeRow r)
    {
        return r.lat() == null || r.lng() == null ? "" : String.format(Locale.US, "%.5f, %.5f", r.lat(), r.lng());
    }

    /** The table: title, position, type. A named class (Jandex). */
    static final class Model extends AbstractTableModel
    {
        private static final String[] COLUMNS = {"Title", "Position", "Type"};
        private final NativePerfPanel panel;

        Model(NativePerfPanel panel)
        {
            this.panel = panel;
        }

        @Override
        public int getRowCount()
        {
            return panel.rowList.size();
        }

        @Override
        public int getColumnCount()
        {
            return COLUMNS.length;
        }

        @Override
        public String getColumnName(int c)
        {
            return COLUMNS[c];
        }

        @Override
        public Object getValueAt(int r, int c)
        {
            final NativeRow row = panel.rowList.get(r);
            return switch (c)
            {
                case 0 -> row;
                case 1 -> position(row);
                default -> row.type() == null ? "" : row.type();
            };
        }
    }

    /** Renders the title and reports the probe row's paint. A named class (Jandex). */
    static final class TitleRenderer extends DefaultTableCellRenderer
    {
        private final NativePerfPanel panel;

        TitleRenderer(NativePerfPanel panel)
        {
            this.panel = panel;
        }

        @Override
        public Component getTableCellRendererComponent(JTable t, Object value, boolean selected, boolean focus, int row,
                int col)
        {
            final NativeRow r = (NativeRow) value;
            final Component c = super.getTableCellRendererComponent(t, r == null ? "" : r.title(), selected, focus, row, col);
            if (r != null) panel.painted(r);
            return c;
        }
    }

    /** TAKX's adds and removes, as the bridge's {@code MapItemsTakx.ManagerRelay}. A named class (Jandex). */
    static final class ManagerRelay implements IMapObjectManagerListener
    {
        private final NativePerfPanel panel;

        ManagerRelay(NativePerfPanel panel)
        {
            this.panel = panel;
        }

        @Override
        public void clientMapObjectAdded(IMapObject mo)
        {
            if (!panel.listening) return;
            panel.observe(mo);
            panel.seen(read(mo));
        }

        @Override
        public void clientMapObjectRemoved(IMapObject mo)
        {
            panel.unobserve(mo);
            if (panel.listening) panel.batcher.remove(mo.getUid());
        }

        @Override
        public void mapObjectPartialDelete(IMapObject mo, long time)
        {
            // History trimmed, the item stays.
        }
    }

    /** Every property change of an observed item, as the bridge's {@code MapItemsTakx.ChangeRelay}. Named (Jandex). */
    static final class ChangeRelay implements PropertyChangeListener
    {
        private final NativePerfPanel panel;

        ChangeRelay(NativePerfPanel panel)
        {
            this.panel = panel;
        }

        @Override
        public void propertyChange(PropertyChangeEvent evt)
        {
            if (!panel.listening || !(evt.getSource() instanceof MapItem item)) return;
            panel.seen(read(item));
        }
    }
}
