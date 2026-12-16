package dev.atakreactive.takx.example.truth;

import gov.tak.api.engine.map.IMapRendererEnums;
import gov.tak.api.engine.map.MapRenderer;
import gov.tak.api.engine.map.MapSceneModel;
import gov.tak.api.location.ILocationProviderManager;
import gov.tak.api.cot.event.CotEvent;
import gov.tak.api.maps.MapItem;
import gov.tak.api.maps.PointMapItem;
import gov.tak.api.maps.coords.GeoPoint;
import gov.tak.api.maps.coords.GeoPointMetaData;
import gov.takx.api.configuration.IProgramEnvironment;
import gov.takx.api.coordinatesystem.CoordinateSystem;
import gov.takx.api.explorer.IExplorable;
import gov.takx.api.explorer.IExplorerDelegate;
import gov.takx.api.explorer.IExplorerManagerDelegate;
import gov.takx.api.explorer.IMapObjectExplorable;
import gov.takx.api.globe.IGlobeDelegate;
import gov.takx.api.globe.IGlobeManager;
import gov.takx.api.coordinatesystem.ILocation;
import gov.takx.api.coordinatesystem.RaptorLocation;
import gov.takx.api.mapobject.IMapObject;
import gov.takx.api.mapobject.IMapObjectManager;
import gov.takx.api.mapobject.IShapeCircleMapObject;
import gov.takx.api.mapobject.IShapeEllipseMapObject;
import gov.takx.api.mapobject.IShapeMapObject;
import gov.takx.api.mapobject.IShapePathMapObject;
import gov.takx.api.mapobject.IShapePolygonMapObject;
import gov.takx.api.mapobject.IShapeRectangleMapObject;
import gov.takx.api.mapobject.MapObjectSpec;
import gov.takx.api.shapes.IIrregularShape;
import gov.takx.api.plugin.IPluginDefinition;
import gov.takx.api.plugin.IRaptorPlugin;
import gov.takx.api.pointdropper.PointDropperConfiguration;
import gov.takx.api.preferences.IPreferenceEntry;
import gov.takx.api.preferences.IPreferenceEntryChangeListener;
import gov.takx.api.preferences.IPreferenceManager;
import gov.takx.api.preferences.IPreferenceMonitor;
import gov.takx.api.preferences.IUserPreferenceManager;
import gov.takx.platform.preferences.PreferencesNode;
import gov.takx.platform.preferences.UserPreferenceEntry;

import javax.swing.JScrollBar;
import javax.swing.UIManager;
import java.awt.Color;
import java.awt.Font;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Ground truth for the Test page (#32, testPage.ts {@code truth}), read from TAKX itself. It is built from the
 * program environment and TAKX's own services only and never sees a bridge, so a value can't be copied from what the
 * bridge under test reports (review round 2): don't add a bridge, a panel or {@code ExamplePlugin.currentBridge} to
 * it.
 * <p>
 * It lives in a package of its own (#44 review round 1), so the compiler keeps it away from the example's
 * package-private state ({@code ExamplePlugin.currentBridge}, {@code currentPanel}, {@code currentChecks}: the bridge
 * and what the page reported), and {@code TakxTruthSourceGuardTest} allows it only TAKX and JDK types, with no
 * reflection and no unicode escapes.
 * <p>
 * Inside a headless session a check whose bridge method exists but whose key is missing fails ("Java sent no expected
 * ..."), so each Phase 3 ticket adds its part here, through TAKX's own APIs (docs/decisions/32-test-page-port.md):
 * <ul>
 * <li>location and camera (#45, docs/decisions/45-location-camera-coords.md): {@link #prepare} sets a known self
 * position with {@code ILocationProviderManager.setFixedLocation} (a session's ProjectData has no fix, and a null fix
 * fails); {@code selfLocation} = {@code {"lat":..,"lng":..}} read back from TAKX's self marker (or, if TAKX blanks
 * the marker, the provider's fix); {@code mapCenter} = {@code {"lat":..,"lng":..}} from the primary globe's camera;
 * {@link #moveSelf} moves the self position for the {@code selfLocationChanged} check; {@link #metresPerPixel} is
 * TAKX's map scale for the {@code pan-to-zoom} check;</li>
 * <li>map groups (#47, docs/decisions/47-map-groups-spike.md): {@code mapGroups} = the names of the top-level groups
 * of TAKX's default Explorer (its root's child groups), '|'-joined, sorted as the contract says (name ignoring case,
 * then name, then TAKX key), read through {@code IExplorerManagerDelegate};</li>
 * <li>coordinate format (#45): {@link #prepare} sets TAKX's coordinate display format to MGRS, not {@code dd} (the
 * SDK's fallback); {@code coordinateFormat} = TAKX's preference read back through its coordinate system monitor.</li>
 * <li>theme (#52): {@code theme} = {@code {"dark":..,"tokens":{"--takx-…":"…"}}}, read from Swing's {@code UIManager}
 * with this file's own copy of the token table and formats (docs/decisions/52-close-dropdown-and-theme.md), never
 * from the runtime;</li>
 * <li>UI scale (#155): {@code uiScale} = how many Swing px TAKX draws per unscaled px, measured on a Swing
 * {@code JScrollBar} ({@link #uiScaleOnEdt}), for the {@code ui-scale} check (docs/decisions/155-hidpi-zoom.md);</li>
 * <li>shapes (#48): {@link #shape} describes the shape map object with a uid as TAKX holds it (kind, owner tag,
 * geometry, colours), for checks made after the page created it; {@link #addForeignShape} puts a circle on the map
 * the way TAKX's own shape service does, without the bridge, so the page can check that it is not the plugin's.</li>
 * </ul>
 * Every method runs on the EDT (TAKX's object model); the caller hops there. What {@link #prepare} changes lives in
 * the session's throw-away ProjectData (docs/decisions/4-takx-session-throwaway-projectdata.md), so nothing is restored.
 */
public final class TakxTruth
{
    /** The self position {@link #prepare} sets (the spec's fixture point, with a known HAE altitude). */
    public static final double SELF_LAT = 38.8977;
    public static final double SELF_LNG = -77.0365;
    public static final double SELF_HAE = 15.2;

    @SuppressWarnings("unused") // kept for later truth that needs the program environment
    private final IProgramEnvironment env;
    private final IMapObjectManager mapObjects;
    private final IGlobeManager globes;
    private final ILocationProviderManager locations;
    private final IUserPreferenceManager preferences;
    private final IExplorerManagerDelegate explorers;

    /** Each TAKX service may be null if TAKX didn't provide it; the matching key is then missing or {@code null}. */
    public TakxTruth(IProgramEnvironment env, IMapObjectManager mapObjects, IGlobeManager globes,
            ILocationProviderManager locations, IUserPreferenceManager preferences, IExplorerManagerDelegate explorers)
    {
        this.explorers = explorers;
        this.env = env;
        this.mapObjects = mapObjects;
        this.globes = globes;
        this.locations = locations;
        this.preferences = preferences;
    }

    /** Puts TAKX into the known state the Test page checks against: the self position and the coordinate format. EDT. */
    public void prepare()
    {
        if (locations != null) locations.setFixedLocation(new GeoPoint(SELF_LAT, SELF_LNG, SELF_HAE));
        if (preferences != null) preferences.put(UserPreferenceEntry.COORDINATE_SYSTEM, CoordinateSystem.MGRS.getName());
    }

    /** Moves TAKX's self position to (lat, lng), as a new fix would (the {@code selfLocationChanged} check). EDT. */
    public void moveSelf(double lat, double lng)
    {
        if (locations != null) locations.setFixedLocation(new GeoPoint(lat, lng, SELF_HAE));
    }

    /**
     * TAKX's own map scale now, in metres per pixel ({@code MapSceneModel.gsd} of the primary globe's scene, the model
     * TAKX's {@code GlobeViewController} zooms with), or NaN without a globe. For the {@code pan-to-zoom} check (#45
     * review round 1). EDT.
     */
    public double metresPerPixel()
    {
        final IGlobeDelegate globe = globes == null ? null : globes.getPrimaryGlobeDelegate();
        final MapRenderer<?> renderer = globe == null ? null : globe.getPortableMapRenderer();
        final MapSceneModel scene = renderer == null ? null
                : renderer.getMapSceneModel(false, IMapRendererEnums.DisplayOrigin.UpperLeft);
        return scene == null ? Double.NaN : scene.gsd;
    }

    /** The owner tag the bridge stamps (BHV-TX-11); read here as TAKX stores it, not through the bridge. */
    static final String OWNER_KEY = "takx-reactive.owner";

    /**
     * What TAKX's map holds under {@code uid} now (#49): {@code {"count":n,"lat":..,"lng":..,"latestTime":..,
     * "latestStale":..,"latestLat":..,"owner":"..","team":".."}} for the last such object TAKX lists: its position
     * (point items only), its latest CoT event's time, stale (epoch ms) and latitude (what TAKX's "Last Report" shows),
     * and its owner tag and team ({@code ""} for none). {@code count} 0 is {@code {"count":0}}. EDT.
     */
    public String cotTrack(String uid)
    {
        if (mapObjects == null || uid == null) return "null";
        int count = 0;
        MapItem last = null;
        for (MapItem i : mapObjects.getMapObjects())
        {
            if (!uid.equals(i.getUid())) continue;
            count++;
            last = i;
        }
        if (last == null) return "{\"count\":0}";
        final StringBuilder b = new StringBuilder("{\"count\":").append(count);
        if (last instanceof PointMapItem p && p.getPoint() != null && p.getPoint().isValid())
        {
            b.append(",\"lat\":").append(p.getPoint().getLatitude()).append(",\"lng\":").append(p.getPoint().getLongitude());
        }
        final CotEvent latest = last.getLatestCotEvent();
        if (latest != null && latest.getTime() != null && latest.getStale() != null)
        {
            b.append(",\"latestTime\":").append(latest.getTime().getMilliseconds())
                    .append(",\"latestStale\":").append(latest.getStale().getMilliseconds());
            if (latest.getPoint() != null) b.append(",\"latestLat\":").append(latest.getPoint().getLatitude());
        }
        return b.append(",\"owner\":").append(json(meta(last, OWNER_KEY))).append(",\"team\":")
                .append(json(meta(last, "team"))).append('}').toString();
    }

    /** String meta, "" when absent, "<malformed>" when it isn't a string. */
    private static String meta(MapItem i, String key)
    {
        try
        {
            return i.getMetaString(key, "");
        } catch (RuntimeException e)
        {
            return "<malformed>";
        }
    }


    /** The values the page compares against, as {@code run-checks}' {@code expect} entries. EDT. */
    public Map<String, String> read()
    {
        final Map<String, String> out = new LinkedHashMap<>();
        if (mapObjects != null || locations != null) out.put("selfLocation", latLng(selfPoint()));
        if (globes != null)
        {
            final IGlobeDelegate globe = globes.getPrimaryGlobeDelegate();
            out.put("mapCenter", latLng(globe == null ? null : globe.getCenterLocation()));
        }
        if (preferences != null) out.put("coordinateFormat", coordinateFormat());
        out.put("theme", themeOnEdt());
        out.put("uiScale", uiScaleOnEdt());
        if (explorers != null) out.put("mapGroups", mapGroups());
        return out;
    }

    /**
     * Puts a friendly marker ({@code a-f-G}, so in TAKX's {@code Markers/CoT 2525/Friendly}) on the map through TAKX's
     * own API, owned by no plugin: the item {@code setGroupVisible} must never change (#47 review round 1). EDT.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public boolean addForeignMarker(String uid, double lat, double lng)
    {
        if (mapObjects == null) return false;
        final PointDropperConfiguration cfg = PointDropperConfiguration.builder("a-f-G").build();
        final IPluginDefinition<? extends IRaptorPlugin> def = (IPluginDefinition) cfg.pluginDefinition();
        return mapObjects.getOrCreateMapObject(MapObjectSpec.builder(def).uid(uid).geoPoint(new GeoPoint(lat, lng))
                .cotType("a-f-G").name("Foreign " + uid).build()) != null;
    }

    /**
     * Whether TAKX shows the map object {@code uid} ({@code IMapObject.isVisible}), or null if there is none. Found
     * through the Explorer: {@code IMapObjectManager.getMapObject} isn't keyed by uid (it returned null in TAKX). EDT.
     */
    public Boolean isVisible(String uid)
    {
        final IMapObject o = byUid(uid);
        return o == null ? null : o.isVisible();
    }

    private IMapObject byUid(String uid)
    {
        final IExplorerDelegate x = explorers == null ? null : explorers.getDefaultExplorerDelegate();
        if (x == null) return null;
        for (IExplorable e : x.getExplorables())
        {
            if (e instanceof IMapObjectExplorable m && m.getMapObject() != null && uid.equals(m.getMapObject().getUid()))
            {
                return m.getMapObject();
            }
        }
        return null;
    }

    /** The Explorer group a map object sits in directly (TAKX's tree, not its CoT-type group), or null. EDT. */
    public String explorerGroupOf(String uid)
    {
        if (explorers == null) return null;
        final IExplorerDelegate x = explorers.getDefaultExplorerDelegate();
        if (x == null) return null;
        for (IExplorable e : x.getExplorables())
        {
            if (e instanceof IMapObjectExplorable m && m.getMapObject() != null && uid.equals(m.getMapObject().getUid()))
            {
                final IExplorable p = x.getParent(e);
                return p == null ? null : p.getDisplayName();
            }
        }
        return null;
    }

    /** Deletes the map object {@code uid} through TAKX, if there is one. EDT. */
    public void deleteMapObject(String uid)
    {
        final IMapObject o = mapObjects == null ? null : byUid(uid);
        if (o != null) mapObjects.deleteMapObject(o);
    }

    /** The Explorer's top-level group names in the contract's order, '|'-joined ('' without an explorer). */
    private String mapGroups()
    {
        final IExplorerDelegate x = explorers.getDefaultExplorerDelegate();
        if (x == null) return "";
        // TAKX doesn't list its root: walk up from any explorable.
        final Iterator<IExplorable> any = x.getExplorables().iterator();
        if (!any.hasNext()) return "";
        IExplorable root = any.next();
        for (int i = 0; i < 32 && x.getParent(root) != null; i++) root = x.getParent(root);
        final List<IExplorable> groups = new ArrayList<>();
        for (IExplorable c : x.getChildren(root)) if (c.isGroup()) groups.add(c);
        groups.sort(Comparator.comparing(IExplorable::getDisplayName, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(IExplorable::getDisplayName)
                .thenComparing(IExplorable::getUniqueKey));
        final List<String> names = new ArrayList<>();
        for (IExplorable g : groups) names.add(g.getDisplayName());
        return String.join("|", names);
    }

    private GeoPoint selfPoint()
    {
        final PointMapItem marker = mapObjects == null ? null : mapObjects.getSelfMarker();
        final GeoPoint onMarker = marker == null ? null : marker.getPoint();
        if (onMarker != null && onMarker.isValid()) return onMarker;
        final GeoPointMetaData fix = locations == null ? null : locations.getCurrentLocation();
        return fix == null ? null : fix.get();
    }

    private String coordinateFormat()
    {
        final IPreferenceMonitor<CoordinateSystem> monitor = preferences.newCoordinateSystemMonitor(cs -> {
        });
        try
        {
            final CoordinateSystem cs = monitor.getCurrentValue();
            if (cs == CoordinateSystem.MGRS) return "mgrs";
            if (cs == CoordinateSystem.DM_DEGREES) return "dm";
            if (cs == CoordinateSystem.DMS_DEGREES) return "dms";
            return "dd";
        } finally
        {
            monitor.dispose();
        }
    }

    // --- shapes (#48)

    /**
     * The shape map object {@code uid} as TAKX holds it, as JSON: {@code kind} (circle, ellipse, rectangle, polygon,
     * polyline, other), {@code owner} (the {@code takx-reactive.owner} tag, {@code ""} for none), {@code title},
     * {@code lineColor}/{@code fillColor} ({@code #AARRGGBB}), {@code lineWidth}, and per kind {@code radius},
     * {@code rings}, {@code semiMajor}, {@code semiMinor}, {@code orientation} or {@code vertices}. {@code "null"} if no
     * shape has the uid. EDT.
     */
    public String shape(String uid)
    {
        if (mapObjects == null || uid == null) return "null";
        for (IMapObject o : mapObjects.getMapObjects())
        {
            if (!(o instanceof IShapeMapObject<?> s) || !uid.equals(o.getUid())) continue;
            final StringBuilder b = new StringBuilder("{");
            b.append("\"kind\":").append(quote(kind(s)));
            b.append(",\"owner\":").append(quote(owner(o)));
            b.append(",\"title\":").append(quote(o.getTitle()));
            b.append(",\"lineColor\":").append(quote(String.format(Locale.ROOT, "#%08X", s.getLineColor().getRGB())));
            b.append(",\"fillColor\":").append(quote(String.format(Locale.ROOT, "#%08X", s.getFillColor().getRGB())));
            b.append(",\"lineWidth\":").append(s.getLineWidth());
            if (s instanceof IShapeCircleMapObject c)
            {
                b.append(",\"radius\":").append(c.getRadius()).append(",\"rings\":").append(c.getRingCount());
            } else if (s instanceof IShapeEllipseMapObject e)
            {
                b.append(",\"semiMajor\":").append(e.getSemiMajorAxis()).append(",\"semiMinor\":").append(e.getSemiMinorAxis())
                        .append(",\"orientation\":").append(e.getOrientation());
            } else if (s instanceof IShapeRectangleMapObject r)
            {
                b.append(",\"vertices\":").append(size(r.getVertices()));
            } else if (s instanceof IIrregularShape p)
            {
                b.append(",\"vertices\":").append(size(p.getVertices()));
            }
            return b.append("}").toString();
        }
        return "null";
    }

    /**
     * Puts a circle with {@code uid} on the map without the bridge, the way TAKX's own shape service builds one (a
     * {@code gov.takx.TOOL/Circle} map object from the manager, no owner tag), for the Test page's foreign-shape
     * check. True if TAKX created it. EDT.
     */
    public boolean addForeignShape(String uid, double lat, double lng)
    {
        return addForeignShape(uid, lat, lng, null);
    }

    /**
     * {@link #addForeignShape} with the owner tag {@code owner} written in its initializer, as another takx-reactive
     * plugin's bridge would (null: no tag). EDT.
     */
    public boolean addForeignShape(String uid, double lat, double lng, String owner)
    {
        if (mapObjects == null) return false;
        final IMapObject o = mapObjects.getOrCreateMapObject(MapObjectSpec.builder("gov.takx.TOOL", "Circle", "example-foreign-" + UUID.randomUUID())
                .uid(uid).name("Foreign circle").location(new RaptorLocation(lat, lng)).cotType("u-d-c-c")
                .initializer(new ForeignCircle(owner)).build());
        return o != null && uid.equals(o.getUid());
    }

    /** {@link #addForeignShape}'s initializer: radius 150 and, if given, an owner tag. */
    private static final class ForeignCircle implements Consumer<IMapObject>
    {
        private final String owner;

        ForeignCircle(String owner)
        {
            this.owner = owner;
        }

        @Override
        public void accept(IMapObject o)
        {
            ((IShapeCircleMapObject) o).setRadius(150);
            if (owner != null) o.setMetaString("takx-reactive.owner", owner);
        }
    }

    // --- the demo pages (#137)

    /**
     * Key {@code key} of plugin {@code owner}'s preference store as TAKX holds it, or null when unset. The store is
     * the node {@code takx-reactive/<owner>/preferences} of TAKX's user preferences
     * (docs/decisions/50-plugin-preference-store.md), named here on purpose rather than through the bridge's class. A
     * key is read only if the node lists it, since TAKX reads an absent key containing '/' as a node path. EDT.
     */
    public String pluginPreference(String owner, String key)
    {
        if (preferences == null || owner == null || key == null) return null;
        final PreferencesNode node = preferences.node(new StoreEntry("takx-reactive/" + owner + "/preferences", preferences));
        return node.keys().contains(key) ? node.get(key, null) : null;
    }

    /** The uids of every map object TAKX holds that carries {@code owner}'s owner tag (BHV-TX-11), in TAKX's order. EDT. */
    public List<String> ownedUids(String owner)
    {
        final List<String> out = new ArrayList<>();
        if (mapObjects == null || owner == null) return out;
        for (IMapObject o : mapObjects.getMapObjects()) if (owner.equals(owner(o))) out.add(o.getUid());
        return out;
    }

    /** Whether TAKX's default Explorer has a group whose display name is {@code name}, at any depth. EDT. */
    public boolean hasGroupNamed(String name)
    {
        final IExplorerDelegate x = explorers == null ? null : explorers.getDefaultExplorerDelegate();
        if (x == null || name == null) return false;
        // TAKX doesn't list its root: walk up from any explorable, then down through the groups.
        final Iterator<IExplorable> any = x.getExplorables().iterator();
        if (!any.hasNext()) return false;
        IExplorable root = any.next();
        for (int i = 0; i < 32 && x.getParent(root) != null; i++) root = x.getParent(root);
        final List<IExplorable> todo = new ArrayList<>(List.of(root));
        for (int seen = 0; !todo.isEmpty() && seen < 100_000; seen++)
        {
            final IExplorable g = todo.remove(todo.size() - 1);
            for (IExplorable c : x.getChildren(g))
            {
                if (!c.isGroup()) continue;
                if (name.equals(c.getDisplayName())) return true;
                todo.add(c);
            }
        }
        return false;
    }

    /** Names a preference node for {@code IPreferenceManager.node}; only its key is used. A named class (Jandex). */
    private static final class StoreEntry implements IPreferenceEntry
    {
        private final String key;
        private final IPreferenceManager manager;
        private final List<IPreferenceEntryChangeListener> listeners = new ArrayList<>();

        StoreEntry(String key, IPreferenceManager manager)
        {
            this.key = key;
            this.manager = manager;
        }

        @Override
        public String getDefaultValue()
        {
            return null;
        }

        @Override
        public String getKey()
        {
            return key;
        }

        @Override
        public String name()
        {
            return key;
        }

        @Override
        public IPreferenceEntry getPreferenceEntry()
        {
            return this;
        }

        @Override
        public IPreferenceManager getPreferenceManager()
        {
            return manager;
        }

        @Override
        public List<IPreferenceEntryChangeListener> getChangeListeners()
        {
            return listeners;
        }
    }

    /** Deletes every map object with {@code uid} (cleanup of {@link #addForeignShape}). EDT. */
    public void deleteForeignShape(String uid)
    {
        if (mapObjects == null) return;
        for (IMapObject o : List.copyOf(mapObjects.getMapObjects()))
        {
            if (uid.equals(o.getUid())) mapObjects.deleteMapObject(o);
        }
    }

    private static String kind(IShapeMapObject<?> s)
    {
        if (s instanceof IShapeCircleMapObject) return "circle";
        if (s instanceof IShapeEllipseMapObject) return "ellipse";
        if (s instanceof IShapeRectangleMapObject) return "rectangle";
        if (s instanceof IShapePolygonMapObject) return "polygon";
        if (s instanceof IShapePathMapObject<?>) return "polyline";
        return "other";
    }

    private static String owner(IMapObject o)
    {
        try
        {
            return o.getMetaString("takx-reactive.owner", "");
        } catch (RuntimeException e)
        {
            return "<malformed>";
        }
    }

    private static int size(List<ILocation> l)
    {
        return l == null ? 0 : l.size();
    }

    /** A JSON string. */
    private static String quote(String v)
    {
        if (v == null) return "null";
        final StringBuilder b = new StringBuilder("\"");
        for (char ch : v.toCharArray())
        {
            if (ch == '"' || ch == '\\') b.append('\\').append(ch);
            else if (ch < 0x20 || ch == '<' || ch == '>' || ch == 0x2028 || ch == 0x2029) b.append('\\').append('u').append(String.format(Locale.ROOT, "%04x", (int) ch));
            else b.append(ch);
        }
        return b.append('"').toString();
    }

    /** {@code {"lat":..,"lng":..}}, or {@code null} (JSON) for no valid point. */
    private static String latLng(GeoPoint p)
    {
        if (p == null || !p.isValid()) return "null";
        return "{\"lat\":" + p.getLatitude() + ",\"lng\":" + p.getLongitude() + "}";
    }

    // --- UI scale (#155)

    /**
     * FlatLaf's default font size in Swing px when TAKX is not scaled, on GNOME (11 pt at 96 DPI): the fallback basis
     * when the look and feel has no {@code ScrollBar.width}.
     */
    static final float FONT_PX_AT_1X = 15f;

    /**
     * TAKX's UI scale as Swing draws it: a vertical {@code JScrollBar}'s preferred width in Swing px over
     * {@code UIManager}'s {@code ScrollBar.width}, the unscaled width the look and feel asks for. FlatLaf scales every
     * size by its user scale (from the desktop's font DPI, or {@code -Dflatlaf.uiScale}), so this is the scale TAKX's
     * own components are drawn at, measured on a Swing component, not read from FlatLaf's scale API (which the
     * runtime uses). A Java2D scale ({@code GDK_SCALE}, {@code -Dsun.java2d.uiScale}) is already in every Swing px, so
     * it isn't in this number. Without {@code ScrollBar.width}: the default font's size over 15 px. JSON
     * {@code {"scale":..,"fontPx":..,"basis":..}}. EDT.
     */
    static String uiScaleOnEdt()
    {
        Font f = UIManager.getFont("defaultFont");
        if (f == null) f = UIManager.getFont("Label.font");
        final float px = f == null ? FONT_PX_AT_1X : f.getSize2D();
        final int base = UIManager.getInt("ScrollBar.width");
        final double scale;
        final String basis;
        if (base > 0)
        {
            final int w = new JScrollBar(JScrollBar.VERTICAL).getPreferredSize().width;
            scale = (double) w / base;
            basis = "JScrollBar " + w + " Swing px / ScrollBar.width " + base;
        } else
        {
            scale = px / FONT_PX_AT_1X;
            basis = "defaultFont / " + FONT_PX_AT_1X + " px";
        }
        return "{\"scale\":" + scale + ",\"fontPx\":" + px + ",\"basis\":" + json(basis) + "}";
    }

    // --- theme (#52)

    /** Token name, UIManager key, kind (c colour, f font family, s font size): the contract, copied on purpose. */
    private static final String[][] THEME = {
            {"--takx-color-background", "Panel.background", "c"},
            {"--takx-color-foreground", "Label.foreground", "c"},
            {"--takx-color-foreground-muted", "Label.disabledForeground", "c"},
            {"--takx-color-accent", "Component.accentColor", "c"},
            {"--takx-color-on-accent", "Button.default.foreground", "c"},
            {"--takx-color-border", "Component.borderColor", "c"},
            {"--takx-color-separator", "Separator.foreground", "c"},
            {"--takx-color-input-background", "TextField.background", "c"},
            {"--takx-color-input-foreground", "TextField.foreground", "c"},
            {"--takx-color-button-background", "Button.background", "c"},
            {"--takx-color-button-foreground", "Button.foreground", "c"},
            {"--takx-color-selection-background", "List.selectionBackground", "c"},
            {"--takx-color-selection-foreground", "List.selectionForeground", "c"},
            {"--takx-font-family", "defaultFont", "f"},
            {"--takx-font-size", "defaultFont", "s"}};

    /** TAKX's look and feel as the page should have it, as JSON. EDT, like every reading here. */
    private static String themeOnEdt()
    {
        final StringBuilder t = new StringBuilder();
        for (String[] row : THEME)
        {
            final Object v = UIManager.get(row[1]);
            String css = null;
            if (row[2].equals("c") && v instanceof Color c)
            {
                css = String.format("#%02x%02x%02x", c.getRed(), c.getGreen(), c.getBlue())
                        + (c.getAlpha() == 255 ? "" : String.format("%02x", c.getAlpha()));
            } else if (row[2].equals("f") && v instanceof Font f)
            {
                css = "\"" + f.getFamily().replace("\\", "\\\\").replace("\"", "\\\"") + "\", sans-serif";
            } else if (row[2].equals("s") && v instanceof Font f)
            {
                css = f.getSize() + "px";
            }
            if (css == null) continue;
            if (t.length() > 0) t.append(',');
            t.append(json(row[0])).append(':').append(json(css));
        }
        final Object flag = UIManager.get("laf.dark");
        return "{\"dark\":" + Boolean.TRUE.equals(flag) + ",\"tokens\":{" + t + "}}";
    }

    private static String json(String s)
    {
        final StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray())
        {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20) b.append('\\').append('u').append(String.format("%04x", (int) c)); // no unicode escape in this source
            else b.append(c);
        }
        return b.append('"').toString();
    }
}
