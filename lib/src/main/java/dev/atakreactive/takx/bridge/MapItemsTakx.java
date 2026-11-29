package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;
import gov.tak.api.maps.PointMapItem;
import gov.tak.api.maps.coords.GeoPoint;
import gov.takx.api.coordinatesystem.ILocation;
import gov.takx.api.coordinatesystem.RaptorLocation;
import gov.takx.api.globe.IGlobeDelegate;
import gov.takx.api.globe.IGlobeManager;
import gov.takx.api.mapobject.IMapObject;
import gov.takx.api.mapobject.IMapObjectController;
import gov.takx.api.mapobject.IMapObjectManager;
import gov.takx.api.mapobject.IMapObjectManagerListener;
import gov.takx.api.mapobject.IMapObjectSelectListener;
import gov.takx.api.mapobject.IShapeMapObject;
import gov.takx.api.mapobject.MapObjectSelectEvent;
import gov.takx.api.mapobject.MapObjectSpec;
import gov.takx.api.plugin.IPluginDefinition;
import gov.takx.api.plugin.IRaptorPlugin;
import gov.takx.api.pointdropper.PointDropperConfiguration;
import gov.takx.api.shapes.ICircle;
import gov.takx.api.shapes.IEllipse;
import gov.takx.api.shapes.IIrregularShape;
import gov.takx.api.shapes.IPolygon;
import gov.takx.api.shapes.IRectangle;
import gov.takx.api.shapes.IRegularShape;
import gov.takx.api.shapes.IRingedShape;
import gov.takx.api.shapes.IShape;

import java.awt.Color;
import java.awt.Point;
import java.awt.event.MouseEvent;
import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * {@link MapItemsHost} on TAKX 5.8's object model (#46; decisions in docs/decisions/46-markers-and-map-items.md):
 * <ul>
 * <li><b>Items</b> are every {@link IMapObject} {@link IMapObjectManager#getMapObjects()} holds, plus the self marker
 * if it isn't among them. A uid is {@link MapItem#getUid()}; the manager's own key ({@code family/type/unitId}) is
 * not a uid, so lookups by uid scan.</li>
 * <li><b>Markers</b> are created like TAKX's point dropper does ({@code IPointDropperService.dropPoint}): the CoT
 * type's synthetic plugin definition from {@link PointDropperConfiguration}, then
 * {@link IMapObjectManager#getOrCreateMapObject} with a {@link MapObjectSpec} carrying the caller's uid and the
 * owner-stamping initializer (BHV-TX-11). A fresh unit id makes the manager key new, so TAKX builds a new object and
 * runs the initializer; the duplicate-uid check is the domain's.</li>
 * <li><b>Changes</b> come from {@link IMapObjectManagerListener} (adds, removes) and a {@link PropertyChangeListener}
 * on each item (TAKX fires one for every setter, metadata included), attached while the item stream runs.</li>
 * <li><b>Selection and clicks</b> come from the primary globe's {@link IGlobeDelegate#addSelectListener}:
 * {@code MapObjectSelectEvent.Selected} with an object is a selection (TAKX posts it for a click on an item and for
 * {@link IMapObjectManager#setSelected}); a left click with no map object is a map click, a right click with no map
 * object a long press, at {@link IGlobeDelegate#getGlobeLocationFromPoint}.</li>
 * </ul>
 * Only loaded inside TAKX: its types need TAKX's runtime.
 */
final class MapItemsTakx implements MapItemsHost
{
    /** TAKX's CoT type for "no type". */
    static final String NO_TYPE = "no-defined-type";

    private final TakxServices services;
    private final List<ItemListener> itemListeners = new CopyOnWriteArrayList<>();
    private final List<SelectionListener> selectionListeners = new CopyOnWriteArrayList<>();
    private final ManagerRelay managerRelay = new ManagerRelay(this);
    private final ChangeRelay changeRelay = new ChangeRelay(this);
    private final SelectRelay selectRelay = new SelectRelay(this);
    /** Items carrying {@link #changeRelay} (identity). EDT, or TAKX's add/remove thread, under its lock. */
    private final Set<IMapObject> observed = Collections.newSetFromMap(new IdentityHashMap<>());
    private IGlobeDelegate selectionGlobe; // EDT
    private volatile IMapObjectManager manager;

    MapItemsTakx(TakxServices services)
    {
        this.services = services;
    }

    /**
     * TAKX's map object manager. Resolved on the EDT the first time (TakxServices resolves on the EDT only), then
     * cached, so a change TAKX reports on another thread (BHV-MI-26/27) can still ask {@link #isOnMap}.
     */
    private IMapObjectManager manager()
    {
        IMapObjectManager m = manager;
        if (m == null)
        {
            m = services.get(IMapObjectManager.class);
            manager = m;
        }
        return m;
    }

    @Override
    public List<MapItem> items()
    {
        final IMapObjectManager m = manager();
        final List<MapItem> out = new ArrayList<>(m.getMapObjects());
        final MapItem self = m.getSelfMarker();
        if (self != null)
        {
            boolean found = false;
            for (MapItem i : out) if (i == self) found = true;
            if (!found) out.add(self);
        }
        return out;
    }

    @Override
    public boolean isOnMap(MapItem item)
    {
        if (!(item instanceof IMapObject mo)) return false;
        final String key = mo.getKey();
        return key != null && manager().getMapObjectController(key) != null;
    }

    @Override
    public boolean isPointMarker(MapItem item)
    {
        return item instanceof PointMapItem && !(item instanceof IShapeMapObject);
    }

    @Override
    public MapItemSerializer.Item read(MapItem item)
    {
        final MapItemSerializer.Item i = new MapItemSerializer.Item();
        i.uid = item.getUid();
        final String type = item.getCotType();
        i.type = type == null || NO_TYPE.equals(type) ? "" : type;
        i.title = item.getTitle();
        i.callsign = metaString(item, "callsign");
        i.team = metaString(item, "team");
        i.how = metaString(item, "how");
        i.remarks = item.getRemarks();
        i.speed = item.getSpeedInMps();
        i.bearing = item.getHeading();
        if (item instanceof IMapObject mo)
        {
            i.visible = mo.isVisible();
            i.group = mo.getGroupName();
            final boolean drag = mo.isAllowDrag();
            i.movable = metaBool(item, "movable", drag);
            i.editable = metaBool(item, "editable", drag);
            if (mo instanceof IShapeMapObject<?> shape)
            {
                readShape(i, shape);
            } else
            {
                i.point = true;
                if (mo.hasLocation())
                {
                    final GeoPoint p = mo.getLocation();
                    if (p != null)
                    {
                        i.lat = p.getLatitude();
                        i.lng = p.getLongitude();
                        i.alt = p.getAltitude();
                    }
                }
                // iconUri: only an icon set on the item, not its type's default (TY-MapItemData "markers with an icon URI").
                final URI icon = mo.getIconImageURI();
                URI def = null;
                try
                {
                    def = mo.getDefaultIconURI();
                } catch (RuntimeException e)
                {
                    // no plugin definition: any icon counts as set
                }
                if (icon != null && !icon.equals(def)) i.iconUri = icon.toString();
            }
        }
        return i;
    }

    /** String meta, or '' when absent or stored as another type (TAKX's getMetaString throws then). */
    private static String metaString(MapItem item, String key)
    {
        try
        {
            return item.getMetaString(key, "");
        } catch (RuntimeException e)
        {
            return "";
        }
    }

    private static boolean metaBool(MapItem item, String key, boolean fallback)
    {
        if (!item.hasMetaValue(key)) return fallback;
        final String text = MapItemsMeta.text(item, key);
        return text == null ? fallback : Boolean.parseBoolean(text);
    }

    /** Shape fields (BHV-MI-13). #48 owns how its shapes look; this reads what TAKX draws. */
    private static void readShape(MapItemSerializer.Item i, IShapeMapObject<?> s)
    {
        i.point = false;
        i.editable = s.isEditable();
        i.movable = s.isAllowDrag();
        i.strokeColor = argb(s.getLineColor());
        i.fillColor = argb(s.getFillColor());
        i.strokeWeight = s.getLineWidth();
        if (s instanceof ICircle c)
        {
            centre(i, s);
            i.radius = c.getRadius();
            i.rings = (double) ((IRingedShape) c).getRingCount();
        } else if (s instanceof IEllipse e)
        {
            centre(i, s);
            i.width = e.getSemiMajorAxis() * 2;
            i.length = e.getSemiMinorAxis() * 2;
            i.angle = ((IRegularShape) e).getOrientation();
        } else if (s instanceof IRectangle r)
        {
            i.points = points(r.getVertices());
            i.closed = true;
        } else if (s instanceof IIrregularShape p)
        {
            i.points = points(p.getVertices());
            i.closed = p instanceof IPolygon;
        }
    }

    private static void centre(MapItemSerializer.Item i, IShape s)
    {
        final ILocation c = s.getLocation();
        if (c != null)
        {
            i.lat = c.getLatitude();
            i.lng = c.getLongitude();
        }
    }

    private static List<double[]> points(List<ILocation> vs)
    {
        final List<double[]> out = new ArrayList<>();
        if (vs == null) return out;
        for (ILocation v : vs)
        {
            if (v == null) continue;
            out.add(new double[] {v.getLatitude(), v.getLongitude(), v.getAltitude()});
        }
        return out;
    }

    private static Integer argb(Color c)
    {
        return c == null ? null : c.getRGB();
    }

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public IMapObject createMarker(MarkerSpec spec, Consumer<IMapObject> initializer)
    {
        // As IPointDropperService.dropPoint, with the caller's uid: the CoT type's (synthetic) plugin definition.
        final PointDropperConfiguration cfg = PointDropperConfiguration.builder(spec.type).build();
        final IPluginDefinition<? extends IRaptorPlugin> def = (IPluginDefinition) cfg.pluginDefinition();
        final MapObjectSpec s = MapObjectSpec.builder(def)
                .uid(spec.uid)
                .geoPoint(new GeoPoint(spec.lat, spec.lng))
                .cotType(spec.type)
                .name(spec.title)
                .initializer(initializer)
                .build();
        try
        {
            return manager().getOrCreateMapObject(s);
        } catch (RuntimeException e)
        {
            // CreationFailedException is a RuntimeException; TAKX's aspects may also wrap it in another.
            TakxBridge.log.warn("[takx-reactive] addMarker: TAKX failed to create {}", spec.uid, e);
            return null;
        }
    }

    @Override
    public void applyMarker(MapItem item, MarkerChange change)
    {
        final IMapObject mo = (IMapObject) item;
        if (change.title != null)
        {
            mo.setName(change.title);
            mo.setTitle(change.title);
        }
        if (change.type != null) mo.setCotType(change.type);
        if (change.lat != null && change.lng != null)
        {
            final GeoPoint now = mo.getLocation();
            final double alt = now != null ? now.getAltitude() : Double.NaN;
            final RaptorLocation loc = Double.isFinite(alt) ? new RaptorLocation(change.lat, change.lng, alt)
                    : new RaptorLocation(change.lat, change.lng);
            final IMapObjectController c = mo.getController();
            // As a user's drag: through the controller, which persists it; directly if there is none.
            if (c != null) c.sendLocationChangeMessage(loc);
            else mo.setLocation(loc, true);
        }
        if (change.icon != null) setIcon(item, change.icon);
    }

    @Override
    public void setIcon(MapItem item, URI icon)
    {
        ((IMapObject) item).setIconImage(icon);
    }

    @Override
    public void delete(MapItem item)
    {
        manager().deleteMapObject((IMapObject) item);
    }

    @Override
    public void setMeta(MapItem item, String key, Object value)
    {
        if (value instanceof String s)
        {
            item.setMetaString(key, s);
            // remarks is TAKX's own property too (BHV-MI-16): keep them the same.
            if ("remarks".equals(key)) item.setRemarks(s);
        } else if (value instanceof Double d) item.setMetaDouble(key, d);
        else if (value instanceof Boolean b) item.setMetaBoolean(key, b);
        else throw new IllegalArgumentException("meta value " + value);
    }

    @Override
    public String metaText(MapItem item, String key)
    {
        return MapItemsMeta.text(item, key);
    }

    // --- item stream

    @Override
    public void listen(ItemListener l)
    {
        final boolean first = itemListeners.isEmpty();
        itemListeners.add(l);
        if (!first) return;
        final IMapObjectManager m = manager();
        m.addMapObjectManagerListener(managerRelay);
        for (MapItem i : items()) observe(i);
    }

    @Override
    public void unlisten(ItemListener l)
    {
        itemListeners.remove(l);
        if (!itemListeners.isEmpty()) return;
        manager().removeMapObjectManagerListener(managerRelay);
        final List<IMapObject> was;
        synchronized (observed)
        {
            was = new ArrayList<>(observed);
            observed.clear();
        }
        for (IMapObject o : was) o.removePropertyChangeListener(changeRelay);
    }

    private void observe(MapItem item)
    {
        if (!(item instanceof IMapObject mo)) return;
        synchronized (observed)
        {
            if (!observed.add(mo)) return;
        }
        mo.addPropertyChangeListener(changeRelay);
    }

    private void unobserve(MapItem item)
    {
        if (!(item instanceof IMapObject mo)) return;
        synchronized (observed)
        {
            if (!observed.remove(mo)) return;
        }
        mo.removePropertyChangeListener(changeRelay);
    }

    @Override
    public void touch(MapItem item)
    {
        for (ItemListener l : itemListeners) l.changed(item);
    }

    /** TAKX's adds and removes. A named class (Jandex). */
    static final class ManagerRelay implements IMapObjectManagerListener
    {
        private final MapItemsTakx host;

        ManagerRelay(MapItemsTakx host)
        {
            this.host = host;
        }

        @Override
        public void clientMapObjectAdded(IMapObject mo)
        {
            if (host.itemListeners.isEmpty()) return;
            host.observe(mo);
            for (ItemListener l : host.itemListeners) l.added(mo);
        }

        @Override
        public void clientMapObjectRemoved(IMapObject mo)
        {
            host.unobserve(mo);
            for (ItemListener l : host.itemListeners) l.removed(mo);
        }

        @Override
        public void mapObjectPartialDelete(IMapObject mo, long time)
        {
            // History trimmed, the item stays.
        }
    }

    /** Every property change of an observed item. A named class (Jandex). */
    static final class ChangeRelay implements PropertyChangeListener
    {
        private final MapItemsTakx host;

        ChangeRelay(MapItemsTakx host)
        {
            this.host = host;
        }

        @Override
        public void propertyChange(PropertyChangeEvent evt)
        {
            if (!(evt.getSource() instanceof MapItem item)) return;
            for (ItemListener l : host.itemListeners) l.changed(item);
        }
    }

    // --- selection and clicks

    @Override
    public boolean listenSelection(SelectionListener l)
    {
        selectionListeners.add(l);
        if (selectionGlobe != null) return true;
        final IGlobeDelegate g = services.find(IGlobeManager.class).map(IGlobeManager::getPrimaryGlobeDelegate).orElse(null);
        if (g == null)
        {
            TakxBridge.log.warn("[takx-reactive] no primary globe: itemSelected, mapClick and mapLongPress can't fire");
            return false;
        }
        g.addSelectListener(selectRelay);
        selectionGlobe = g;
        return true;
    }

    @Override
    public void unlistenSelection(SelectionListener l)
    {
        selectionListeners.remove(l);
        if (!selectionListeners.isEmpty() || selectionGlobe == null) return;
        selectionGlobe.removeSelectListener(selectRelay);
        selectionGlobe = null;
    }

    /** The primary globe's select events. A named class (Jandex). */
    static final class SelectRelay implements IMapObjectSelectListener
    {
        private final MapItemsTakx host;

        SelectRelay(MapItemsTakx host)
        {
            this.host = host;
        }

        @Override
        public void selected(MapObjectSelectEvent e)
        {
            if (e.isMapObjectSelected())
            {
                if (!e.hasMapObjects()) return; // a deselection
                final IMapObject mo = e.getMapObjects().get(0);
                if (mo == null) return;
                for (SelectionListener l : host.selectionListeners) l.selected(mo);
                return;
            }
            final boolean left = e.isLeftClick();
            if ((!left && !e.isRightClick()) || e.hasMapObjects()) return;
            final MouseEvent me = e.getMouseEvent();
            final IGlobeDelegate g = host.selectionGlobe;
            if (me == null || g == null) return;
            final Point p = me.getPoint();
            final GeoPoint at = g.getGlobeLocationFromPoint(p);
            if (at == null) return; // off the globe
            for (SelectionListener l : host.selectionListeners)
            {
                if (left) l.click(at.getLatitude(), at.getLongitude());
                else l.longPress(at.getLatitude(), at.getLongitude());
            }
        }
    }
}
