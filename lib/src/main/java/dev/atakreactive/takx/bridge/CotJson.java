package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CoT JSON on both sides of the bridge (#49, spec TY-CotEventData), with no TAKX type, so JUnit covers all of it:
 * <ul>
 * <li><b>Outbound</b> ({@code sendCot}, {@code sendCotToContacts}, BHV-CO-07): {@link #outbound} reads a page's
 * {@code CotEventData} into an {@link Out} (required {@code uid}/{@code type}/{@code lat}/{@code lng}; {@code how}
 * and {@code alt} defaults; only {@code detail.contact} and {@code detail.__group}; {@code time},
 * {@code callsign}, {@code team} ignored), {@link #staleSeconds} applies the stale rule, and {@link #xml} writes
 * the CoT XML TAKX parses, with the host's time.</li>
 * <li><b>Inbound</b> ({@code cotReceived}, BHV-CO-05/06/11): {@link In} is what the TAKX side read from a received
 * {@code CotEvent}; {@link #receivable} is the point rule, {@link #event} the {@code CotEventData} object and
 * {@link #batch} the coalesced array (latest per uid).</li>
 * </ul>
 * Error strings are the contract's (JM-sendCot): {@link Refused#result} is what the page gets.
 */
final class CotJson
{
    /** {@code how} when the page sends none (BHV-CO-07). */
    static final String DEFAULT_HOW = "h-g-i-g-o";
    /** {@code stale} in seconds when the page sends none. */
    static final long DEFAULT_STALE_S = 300;
    /** The largest outbound {@code stale}, in seconds: a larger value is an epoch time (27-shapes-and-cot-port.md). */
    static final double MAX_STALE_S = 1e9;
    /** TAK's "unknown" for heights and errors. */
    static final double UNKNOWN = 9_999_999.0;

    private static final DateTimeFormatter COT_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC);

    private CotJson()
    {
    }

    /** A send refused: {@link #result} is the exact error string the method returns; nothing is sent. */
    static final class Refused extends RuntimeException
    {
        final String result;

        Refused(String result)
        {
            super(result, null, false, false);
            this.result = result;
        }

        static Refused invalidEvent(String reason)
        {
            return new Refused("invalid CoT event: " + reason);
        }
    }

    // --- outbound

    /** An outbound event, validated. */
    static final class Out
    {
        String uid;
        String type;
        String how = DEFAULT_HOW;
        double lat;
        double lng;
        double alt;
        long staleSeconds = DEFAULT_STALE_S;
        /** {@code detail.contact}'s attributes, or null. */
        Map<String, String> contact;
        /** {@code detail.__group}'s attributes, or null. */
        Map<String, String> group;

        /** {@code contact@callsign}, or null. */
        String callsign()
        {
            return contact == null ? null : contact.get("callsign");
        }
    }

    /** The page's {@code cotJson} as an object; anything else throws {@link Refused} ({@code 'invalid CoT event: …'}). */
    static Map<String, Object> parse(String cotJson)
    {
        try
        {
            return JsonArgs.object(cotJson);
        } catch (BridgeCalls.InvalidInput e)
        {
            throw Refused.invalidEvent(e.getMessage());
        }
    }

    /**
     * Reads a page's {@code CotEventData} (BHV-CO-07), without the stale rule ({@link #staleSeconds}, checked after it).
     * Throws {@link Refused} with {@code 'invalid CoT event: <reason>'}.
     */
    static Out outbound(Map<String, Object> o)
    {
        try
        {
            final Out out = new Out();
            out.uid = xmlSafe("uid", JsonArgs.nonEmpty("uid", JsonArgs.string(o, "uid", null)));
            out.type = xmlSafe("type", JsonArgs.nonEmpty("type", JsonArgs.string(o, "type", null)));
            out.lat = JsonArgs.latitude(JsonArgs.requiredNumber(o, "lat"));
            out.lng = JsonArgs.longitude(JsonArgs.requiredNumber(o, "lng"));
            final String how = JsonArgs.string(o, "how", null);
            if (how != null && !how.isEmpty()) out.how = xmlSafe("how", how);
            out.alt = JsonArgs.number(o, "alt", 0.0);
            final Object detail = o.get("detail");
            if (detail != null)
            {
                if (!(detail instanceof Map<?, ?> d)) throw new BridgeCalls.InvalidInput("detail is not an object");
                out.contact = attributes("contact", d.get("contact"));
                out.group = attributes("__group", d.get("__group"));
            }
            return out;
        } catch (BridgeCalls.InvalidInput e)
        {
            throw Refused.invalidEvent(e.getMessage());
        }
    }

    /**
     * The outbound stale rule (BHV-CO-07): whole seconds from now, absent or null → {@value #DEFAULT_STALE_S}, else a
     * whole number in 1..1e9. Throws {@link Refused} with {@code 'invalid stale: <value>'}.
     */
    static long staleSeconds(Map<String, Object> o)
    {
        final Object v = o.get("stale");
        if (v == null) return DEFAULT_STALE_S;
        if (v instanceof Double d && d >= 1 && d <= MAX_STALE_S && d == Math.rint(d)) return d.longValue();
        throw new Refused("invalid stale: " + (v instanceof Double d ? Json.number(d) : Json.encode(v)));
    }

    /** A detail child's attributes: each key an attribute, its value stringified (BHV-CO-07); null when absent. */
    private static Map<String, String> attributes(String name, Object v)
    {
        if (v == null) return null;
        if (!(v instanceof Map<?, ?> m)) throw new BridgeCalls.InvalidInput("detail." + name + " is not an object");
        final Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet())
        {
            final String key = (String) e.getKey();
            if (!isXmlName(key)) throw new BridgeCalls.InvalidInput("detail." + name + " has a key that isn't an XML attribute name: " + Json.quote(key));
            final Object value = e.getValue();
            if (value == null) continue; // a JSON null counts as absent
            final String text = value instanceof String s ? s : value instanceof Double d ? Json.number(d) : Json.encode(value);
            out.put(key, xmlSafe("detail." + name + "." + key, text));
        }
        return out;
    }

    /**
     * The CoT XML for {@code out}, at the host's time {@code nowMs}: {@code time} and {@code start} now, {@code stale}
     * now + {@link Out#staleSeconds}; CE/LE unknown; version 2.0 (BHV-CO-07).
     */
    static String xml(Out out, long nowMs)
    {
        final StringBuilder b = new StringBuilder(256);
        b.append("<event version=\"2.0\"");
        attr(b, "uid", out.uid);
        attr(b, "type", out.type);
        attr(b, "how", out.how);
        attr(b, "time", time(nowMs));
        attr(b, "start", time(nowMs));
        attr(b, "stale", time(nowMs + out.staleSeconds * 1000));
        b.append("><point");
        attr(b, "lat", Json.number(out.lat));
        attr(b, "lon", Json.number(out.lng));
        attr(b, "hae", Json.number(Double.isFinite(out.alt) ? out.alt : 0));
        attr(b, "ce", Json.number(UNKNOWN));
        attr(b, "le", Json.number(UNKNOWN));
        b.append("/><detail>");
        element(b, "contact", out.contact);
        element(b, "__group", out.group);
        b.append("</detail></event>");
        return b.toString();
    }

    /** CoT's time format, UTC with milliseconds. */
    static String time(long epochMs)
    {
        return COT_TIME.format(Instant.ofEpochMilli(epochMs));
    }

    private static void element(StringBuilder b, String name, Map<String, String> attrs)
    {
        if (attrs == null) return;
        b.append('<').append(name);
        for (Map.Entry<String, String> e : attrs.entrySet()) attr(b, e.getKey(), e.getValue());
        b.append("/>");
    }

    private static void attr(StringBuilder b, String name, String value)
    {
        b.append(' ').append(name).append("=\"");
        for (int i = 0; i < value.length(); i++)
        {
            final char c = value.charAt(i);
            switch (c)
            {
                case '&' -> b.append("&amp;");
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&apos;");
                // Attribute values normalize raw whitespace to spaces; references keep it.
                case '\n' -> b.append("&#10;");
                case '\r' -> b.append("&#13;");
                case '\t' -> b.append("&#9;");
                default -> b.append(c);
            }
        }
        b.append('"');
    }

    /** {@code s}, if every character can be carried by XML 1.0 (so TAKX's parser takes it); else invalid input. */
    static String xmlSafe(String what, String s)
    {
        for (int i = 0; i < s.length(); )
        {
            final int c = s.codePointAt(i);
            final boolean ok = c == 0x9 || c == 0xA || c == 0xD || (c >= 0x20 && c <= 0xD7FF) || (c >= 0xE000 && c <= 0xFFFD)
                    || (c >= 0x10000 && c <= 0x10FFFF);
            if (!ok) throw new BridgeCalls.InvalidInput(what + " has a character XML can't carry (U+" + String.format("%04X", c) + ")");
            i += Character.charCount(c);
        }
        return s;
    }

    /** A conservative XML attribute name: a letter or {@code _}, then letters, digits, {@code _ . -}. No namespaces. */
    static boolean isXmlName(String s)
    {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++)
        {
            final char c = s.charAt(i);
            final boolean letter = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
            if (i == 0 ? !letter : !(letter || (c >= '0' && c <= '9') || c == '.' || c == '-')) return false;
        }
        return true;
    }

    /**
     * The item meta a sent event's {@code __group} sets, as TAKX's import sets it (#67 review round 2): with
     * {@code __group}, the kernel's {@code GroupDetailHandler} rules ({@code team} = {@code normalise(name)}, removed
     * without a name; {@code atakRoleType} = {@code role}, left as it is without one; {@code customRole} from
     * {@code exrole}, {@code customRoleAbbreviation} from {@code abbr}, {@code displayAsSymbologyGraphic} from
     * {@code typeicon}, each removed when absent); without it, {@code MarkerImporter}'s clearing of {@code team},
     * {@code atakRoleType}, {@code customRole} and {@code customRoleAbbreviation}. A {@code null} value means "remove";
     * a key that isn't there is left alone. Values are strings or a Boolean.
     */
    static Map<String, Object> groupMeta(Out out, java.util.function.UnaryOperator<String> normalise)
    {
        final Map<String, Object> m = new LinkedHashMap<>();
        final Map<String, String> g = out.group;
        if (g == null)
        {
            for (String k : List.of("team", "atakRoleType", "customRole", "customRoleAbbreviation")) m.put(k, null);
            return m;
        }
        final String name = g.get("name");
        m.put("team", isEmpty(name) ? null : normalise.apply(name));
        if (!isEmpty(g.get("role"))) m.put("atakRoleType", g.get("role"));
        m.put("customRole", isEmpty(g.get("exrole")) ? null : g.get("exrole"));
        m.put("customRoleAbbreviation", isEmpty(g.get("abbr")) ? null : g.get("abbr"));
        m.put("displayAsSymbologyGraphic", isEmpty(g.get("typeicon")) ? null : Boolean.valueOf(Boolean.parseBoolean(g.get("typeicon"))));
        return m;
    }

    private static boolean isEmpty(String s)
    {
        return s == null || s.isEmpty();
    }

    // --- inbound

    /** One element of a received event's {@code <detail>} tree. */
    static final class Node
    {
        final String name;
        final Map<String, String> attributes = new LinkedHashMap<>();
        final List<Node> children = new ArrayList<>();
        String text;

        Node(String name)
        {
            this.name = name;
        }

        Node attr(String k, String v)
        {
            attributes.put(k, v);
            return this;
        }

        Node child(Node c)
        {
            children.add(c);
            return this;
        }

        /** The last child named {@code name} (BHV-CO-06: for a repeated name the last wins), or null. */
        Node last(String name)
        {
            Node found = null;
            for (Node c : children) if (c.name.equals(name)) found = c;
            return found;
        }
    }

    /** A received event as the TAKX side read it (null strings and NaN numbers for absent values). */
    static final class In
    {
        String uid;
        String type;
        String how;
        /** Epoch ms, 0 when absent. */
        long time;
        long stale;
        double lat = Double.NaN;
        double lng = Double.NaN;
        double hae = Double.NaN;
        /** The {@code <detail>} element, or null. */
        Node detail;
    }

    /** Whether a received event goes on the stream: it has a uid and a valid point (BHV-CO-05, BHV-CO-11). */
    static boolean receivable(In e)
    {
        return e != null && e.uid != null && !e.uid.isEmpty() && Double.isFinite(e.lat) && Double.isFinite(e.lng)
                && e.lat >= -90 && e.lat <= 90 && e.lng >= -180 && e.lng <= 180;
    }

    /** The {@code CotEventData} object for a received event (BHV-CO-05). */
    static Json.Obj event(In e)
    {
        final Node d = e.detail;
        final Node contact = d == null ? null : d.last("contact");
        final Node group = d == null ? null : d.last("__group");
        final Double alt = Double.isFinite(e.hae) && e.hae != UNKNOWN ? e.hae : null;
        return Json.obj()
                .string("uid", e.uid)
                .string("type", e.type)
                .number("lat", e.lat, 0)
                .number("lng", e.lng, 0)
                .nullable("alt", alt)
                .string("how", e.how)
                .number("time", e.time, 0)
                .number("stale", e.stale, 0)
                .string("callsign", contact == null ? null : contact.attributes.get("callsign"))
                .string("team", group == null ? null : group.attributes.get("name"))
                .value("detail", d == null ? new LinkedHashMap<String, Object>() : detail(d));
    }

    /**
     * A detail element as JSON (BHV-CO-06): each attribute a string property, then each child element a property named
     * after it (the last of a repeated name wins), then non-empty inner text as {@code _text}.
     */
    static Map<String, Object> detail(Node n)
    {
        final Map<String, Object> o = new LinkedHashMap<>();
        for (Map.Entry<String, String> a : n.attributes.entrySet()) o.put(a.getKey(), a.getValue() == null ? "" : a.getValue());
        for (Node c : n.children) o.put(c.name, detail(c));
        if (n.text != null && !n.text.isEmpty()) o.put("_text", n.text);
        return o;
    }

    /**
     * {@code cotReceived}'s payload for a batch in arrival order: receivable events only, coalesced by uid (the latest
     * wins, BHV-CO-03), as a JSON array; null when nothing is left (no empty array is ever sent). An event that fails to
     * serialize is skipped without affecting the others (BHV-CO-11).
     */
    static String batch(List<In> events)
    {
        final Map<String, In> latest = new LinkedHashMap<>();
        for (In e : events)
        {
            if (!receivable(e)) continue;
            latest.remove(e.uid);
            latest.put(e.uid, e);
        }
        final List<String> out = new ArrayList<>(latest.size());
        for (In e : latest.values())
        {
            try
            {
                out.add(event(e).text());
            } catch (RuntimeException ex)
            {
                TakxBridge.log.warn("[takx-reactive] cotReceived: event {} failed to serialize; skipped", e.uid, ex);
            }
        }
        return out.isEmpty() ? null : "[" + String.join(",", out) + "]";
    }
}
