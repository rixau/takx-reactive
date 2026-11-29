package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code MapItemData} on the wire (spec/contract/mapitems.yaml TY-MapItemData; BHV-MI-11..13, BHV-TX-02): the one
 * serializer behind the snapshot, {@code getMapItem}, {@code getPluginMarkers}, {@code getPluginShapes} (#48) and
 * {@code mapItemsChanged}. Pure: it turns an {@link Item}, which {@link MapItemsTakx} reads from TAKX on the EDT (or the
 * thread TAKX notified on, BHV-MI-27), into JSON with the codec. No TAKX type is touched here, so JUnit runs every
 * {@code types/MapItemData.json} case through it.
 * <ul>
 * <li>All 17 base fields are always present; {@code type}, {@code title}, {@code callsign}, {@code team},
 * {@code remarks}, {@code how} default to {@code ''}; {@code group} and {@code iconUri} are {@code null} when
 * absent; {@code lat}/{@code lng}/{@code alt} are {@code null} when absent or not finite; {@code speed} and
 * {@code bearing} are 0 when not finite (BHV-MI-11, BHV-MI-12).</li>
 * <li>Kind-specific fields are written only for their kind and omitted when not finite; a point with a non-finite
 * {@code lat} or {@code lng} is left out of {@code points}; an item is never dropped for a bad number (BHV-MI-12,
 * BHV-MI-13).</li>
 * </ul>
 */
final class MapItemSerializer
{
    private MapItemSerializer()
    {
    }

    /** What the serializer needs from one map item. Plain fields; null means "none". */
    static final class Item
    {
        String uid;
        String type;
        String title;
        /** A point item (marker, track, self): {@code lat}/{@code lng} is its position; itemSelected carries it. */
        boolean point;
        Double lat;
        Double lng;
        Double alt;
        boolean visible;
        String group;
        String callsign;
        String team;
        double speed = Double.NaN;
        double bearing = Double.NaN;
        String remarks;
        String how;
        boolean editable;
        boolean movable;
        String iconUri;
        // Shapes (BHV-MI-13); null = not this kind.
        List<double[]> points; // {lat, lng} or {lat, lng, alt}
        Boolean closed;
        Integer strokeColor; // ARGB
        Integer fillColor; // ARGB
        Double strokeWeight;
        Double radius;
        Double rings;
        Double width;
        Double length;
        Double angle;
    }

    /** The item's MapItemData object. */
    static Json.Obj toObj(Item i)
    {
        final Json.Obj o = Json.obj()
                .string("uid", i.uid)
                .string("type", i.type)
                .string("title", i.title)
                .nullable("lat", i.lat)
                .nullable("lng", i.lng)
                .nullable("alt", i.alt)
                .bool("visible", i.visible)
                .nullableString("group", i.group == null || i.group.isEmpty() ? null : i.group)
                .string("callsign", i.callsign)
                .string("team", i.team)
                .number("speed", i.speed, 0)
                .number("bearing", i.bearing, 0)
                .string("remarks", i.remarks)
                .string("how", i.how)
                .bool("editable", i.editable)
                .bool("movable", i.movable)
                .nullableString("iconUri", i.iconUri);
        if (i.points != null)
        {
            final List<Object> pts = new ArrayList<>();
            for (double[] p : i.points)
            {
                if (p == null || p.length < 2 || !Double.isFinite(p[0]) || !Double.isFinite(p[1])) continue;
                pts.add(geoPoint(p[0], p[1], p.length > 2 ? p[2] : Double.NaN));
            }
            o.value("points", pts);
        }
        if (i.closed != null) o.bool("closed", i.closed);
        if (i.strokeColor != null) o.string("strokeColor", color(i.strokeColor));
        if (i.fillColor != null) o.string("fillColor", color(i.fillColor));
        o.optional("strokeWeight", i.strokeWeight);
        o.optional("radius", i.radius);
        o.optional("rings", i.rings);
        o.optional("width", i.width);
        o.optional("length", i.length);
        o.optional("angle", i.angle);
        return o;
    }

    /** The item's MapItemData JSON text. */
    static String toJson(Item i)
    {
        return toObj(i).text();
    }

    /** A GeoPoint: {@code alt} only when finite (TY-GeoPoint). */
    static Map<String, Object> geoPoint(double lat, double lng, double alt)
    {
        return Json.obj().number("lat", lat, 0).number("lng", lng, 0).optional("alt", alt).fields();
    }

    /** {@code '#AARRGGBB'}, upper case. */
    static String color(int argb)
    {
        return String.format(Locale.ROOT, "#%08X", argb);
    }

    /**
     * An {@code itemSelected} payload (TY-ItemSelectedEvent, BHV-MI-30): {@code uid}, {@code type} and {@code title}
     * always ({@code ''} when none); {@code lat}/{@code lng} only for a point item with a finite position. Never
     * dropped for a bad position (atak-reactive defect BHV-HI-07).
     */
    static String itemSelected(Item i)
    {
        final Json.Obj o = Json.obj().string("uid", i.uid).string("type", i.type).string("title", i.title);
        if (i.point && i.lat != null && i.lng != null && Double.isFinite(i.lat) && Double.isFinite(i.lng))
        {
            o.number("lat", i.lat, 0).number("lng", i.lng, 0);
        }
        return o.text();
    }

    /** A {@code mapClick}/{@code mapLongPress} payload, or null when the point isn't finite (dropped). */
    static String mapClick(double lat, double lng)
    {
        if (!Double.isFinite(lat) || !Double.isFinite(lng)) return null;
        return Json.obj().number("lat", lat, 0).number("lng", lng, 0).text();
    }
}
