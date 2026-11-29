package dev.atakreactive.takx.runtime;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * The host event bus's wire rules (docs/decisions/30-host-event-bus.md, spec/behavior/hostevents.md BHV-HE-01..03,
 * 06): topics, who may publish where, the reserved ids, the limits and the refusal reasons. The SDK checks the same
 * rules first ({@code sdk/src/bridge/hostEventRules.ts}); the runtime is the authority. Pure and stateless.
 */
final class HostEventRules
{
    /** The event name the bus delivers on: {@code window.__atakBridge.emit('__takxHostEvent', envelope)}. */
    static final String CHANNEL = "__takxHostEvent";
    /** Event names starting with this are the runtime's own: the public emit refuses them (10-custom-bridge-names). */
    static final String RESERVED_EVENT_PREFIX = "__takx";
    /** The runtime's own namespace: no page or plugin may publish on it. */
    static final String HOST_NAMESPACE = "takx";
    /** Plugin ids no panel, handle or publisher may have: the runtime's namespace and ConsoleRouter's fallback owner. */
    static final Set<String> RESERVED_IDS = Set.of(HOST_NAMESPACE, ConsoleRouter.UNKNOWN_OWNER);

    static final int MAX_TOPIC_LENGTH = 200;
    static final int MAX_PAYLOAD_BYTES = 64 * 1024;
    static final int MAX_PUBLISHES_PER_SECOND = 100;
    static final int MAX_PAYLOAD_BYTES_PER_SECOND = 1024 * 1024;
    static final int MAX_TOPICS_PER_PANEL = 256;

    // The reasons of 'refused:<reason>' (bridge.ts HostEventRefusal), in check order.
    static final String TOPIC = "topic";
    static final String NAMESPACE = "namespace";
    static final String RESERVED = "reserved";
    static final String SIZE = "size";
    static final String PAYLOAD = "payload";
    static final String RATE = "rate";
    static final String BYTES = "bytes";

    /** The SDK's topic grammar, exactly: a plugin-id namespace, then a name starting with a letter or digit. */
    private static final Pattern TOPIC_PATTERN = Pattern.compile("([a-z0-9._-]{1,64})/[A-Za-z0-9][A-Za-z0-9._:/-]*");

    private HostEventRules()
    {
    }

    /**
     * True if {@code topic} is {@code <namespace>/<name>}: the namespace a valid plugin id ({@link RuntimeData#validId}),
     * the name ASCII letters, digits and {@code . _ - : /} with no empty segment, at most {@link #MAX_TOPIC_LENGTH}.
     */
    static boolean validTopic(String topic)
    {
        if (topic == null || topic.length() > MAX_TOPIC_LENGTH) return false;
        if (!TOPIC_PATTERN.matcher(topic).matches()) return false;
        if (topic.endsWith("/") || topic.contains("//")) return false;
        return RuntimeData.validId(namespaceOf(topic));
    }

    /** The part before the first {@code /}. {@code topic} must be valid. */
    static String namespaceOf(String topic)
    {
        return topic.substring(0, topic.indexOf('/'));
    }

    /** True if {@code id} may own panels, handles and a namespace: a valid plugin id and not reserved. */
    static boolean usableId(String id)
    {
        return RuntimeData.validId(id) && !RESERVED_IDS.contains(id);
    }

    /**
     * The first refusal of the topic and namespace rules for a publish by plugin {@code owner}, or null if it may
     * publish on {@code topic}: {@code topic} (grammar), {@code reserved} ({@code takx/...}, or a reserved owner),
     * {@code namespace} (neither the owner's own namespace nor another plugin's {@code inbox/}).
     */
    static String topicRefusal(String owner, String topic)
    {
        if (!validTopic(topic)) return TOPIC;
        final String ns = namespaceOf(topic);
        if (HOST_NAMESPACE.equals(ns) || owner == null || RESERVED_IDS.contains(owner)) return RESERVED;
        if (ns.equals(owner)) return null;
        if (topic.startsWith(ns + "/inbox/")) return null;
        return NAMESPACE;
    }

    /**
     * The UTF-8 length of {@code s}, as the SDK's {@code TextEncoder} counts it (a lone surrogate is U+FFFD, 3
     * bytes), stopping early once it passes {@code limit}.
     */
    static long utf8Length(String s, long limit)
    {
        long n = 0;
        for (int i = 0; i < s.length() && n <= limit; i++)
        {
            final char c = s.charAt(i);
            if (c < 0x80) n += 1;
            else if (c < 0x800) n += 2;
            else if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1)))
            {
                n += 4;
                i++;
            } else n += 3;
        }
        return n;
    }

    /**
     * The size the limits count: UTF-8 bytes of the canonical payload text that goes into every envelope. The script
     * that carries an envelope to a page ({@code BridgeInjector.emitScript}) at most doubles it (only {@code \} and
     * {@code "} are escaped again there), so 64 KiB and 1 MiB/s of this bound each recipient's script to about
     * 128 KiB per event and 2 MiB a second per publishing panel, plus the stamped fields.
     */
    static long deliveredBytes(String canonical)
    {
        return utf8Length(canonical, Long.MAX_VALUE - 4);
    }

    /** A page-supplied string for a log line: quoted with the script escapes and cut to {@code max} characters. */
    static String forLog(String s, int max)
    {
        if (s == null) return "null";
        return Json.quote(s.length() > max ? s.substring(0, max) + "…" : s);
    }
}
