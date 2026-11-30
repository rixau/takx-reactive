package dev.atakreactive.takx.example;

import gov.tak.api.comms.commo.ICommonCommoManager;

import java.lang.reflect.Method;
import java.time.Instant;

/**
 * The Test page's {@code cot-stream-receives} stimulus (#49, docs/decisions/49-cot-send-receive.md): CoT arriving as
 * if from the network, without a network. TAKX 5.8 doesn't pass CoT dispatched internally ({@code ICotEventReceiver})
 * to {@code ICommonCommoManager}'s CoT listeners, which only see what commo received, so a page can't see its own
 * internal sends on the stream. This hands a CoT message to TAKX's own commo receive entry,
 * {@code CommonCommoManager.cotMessageReceived(String, String)}, which parses it and notifies every CoT listener
 * (TAKX's importer and the bridge's stream alike), exactly as commo does for a message off the wire. Nothing is sent.
 * <p>
 * That method comes from commo's {@code CoTMessageListener} interface, whose jar the example doesn't compile against,
 * so it is called by name. Test-only; never through the bridge under test.
 */
final class CotInjection
{
    private final ICommonCommoManager commo;
    /** TAKX's receive entry, looked up once. */
    private volatile Method entry;

    CotInjection(ICommonCommoManager commo)
    {
        this.commo = commo;
    }

    /**
     * Delivers a CoT event {@code uid} of type {@code type} at (lat, lng), stale in 60 s, to TAKX's CoT listeners, on
     * the calling thread. False if TAKX has no commo manager or no such entry.
     */
    boolean receive(String uid, String type, double lat, double lng)
    {
        return receive(uid, type, lat, lng, uid, 60);
    }

    /**
     * As {@link #receive(String, String, double, double)}, with the contact callsign (TAKX's title for the marker) and
     * the stale time given: the Perf harness's load generator (#103, {@code PerfLoad}).
     */
    boolean receive(String uid, String type, double lat, double lng, String callsign, long staleSeconds)
    {
        if (commo == null) return false;
        final Instant now = Instant.now();
        final String xml = "<event version=\"2.0\" uid=\"" + xmlAttr(uid) + "\" type=\"" + xmlAttr(type) + "\" how=\"m-g\" time=\""
                + now + "\" start=\"" + now + "\" stale=\"" + now.plusSeconds(staleSeconds) + "\"><point lat=\"" + lat + "\" lon=\"" + lng
                + "\" hae=\"9999999.0\" ce=\"9999999.0\" le=\"9999999.0\"/><detail><contact callsign=\"" + xmlAttr(callsign)
                + "\"/></detail></event>";
        try
        {
            Method m = entry;
            if (m == null) entry = m = commo.getClass().getMethod("cotMessageReceived", String.class, String.class);
            m.invoke(commo, xml, "takx-reactive-test");
            return true;
        } catch (ReflectiveOperationException | RuntimeException e)
        {
            ExamplePlugin.log.warn("[example] injecting CoT {} through TAKX's commo receive entry failed", uid, e);
            return false;
        }
    }

    private static String xmlAttr(String s)
    {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;");
    }
}
