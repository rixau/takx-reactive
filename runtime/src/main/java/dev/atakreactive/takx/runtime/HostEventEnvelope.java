package dev.atakreactive.takx.runtime;

import java.util.Objects;

/**
 * One accepted publish, ready for fan-out (docs/decisions/30-host-event-bus.md, Phase 3 step 2). The payload is
 * already the codec's canonical text of a strict parse ({@link Json#canonical}): exactly one value, so it can't add
 * keys. The wire text puts it <b>first</b> and the runtime-stamped fields after it:
 * {@code {"payload":<canonical>,"topic":…,"from":…,"panel":…|null,"self":…}}. Only {@code self} differs per
 * recipient, so the two texts are built once each, on first use.
 * <p>
 * Built and used on the publishing thread only (the fan-out loop runs there).
 */
final class HostEventEnvelope
{
    final String topic;
    final String payload;
    final String from;
    final String panel;
    /** Who published: the {@link PanelHostEvents} of a page, or the {@link HostEvents} handle of plugin Java. */
    final Object source;
    private String withSelf;
    private String withoutSelf;

    HostEventEnvelope(String topic, String canonicalPayload, String from, String panel, Object source)
    {
        this.topic = Objects.requireNonNull(topic, "topic");
        this.payload = Objects.requireNonNull(canonicalPayload, "payload");
        this.from = Objects.requireNonNull(from, "from");
        this.panel = panel;
        this.source = Objects.requireNonNull(source, "source");
    }

    /** The wire text for a recipient; {@code self} is true only for the publishing page's own copy. */
    String text(boolean self)
    {
        if (self)
        {
            if (withSelf == null) withSelf = build(true);
            return withSelf;
        }
        if (withoutSelf == null) withoutSelf = build(false);
        return withoutSelf;
    }

    private String build(boolean self)
    {
        return "{\"payload\":" + payload
                + ",\"topic\":" + Json.quote(topic)
                + ",\"from\":" + Json.quote(from)
                + ",\"panel\":" + (panel == null ? "null" : Json.quote(panel))
                + ",\"self\":" + self + "}";
    }

    /** The event as a Java listener gets it. */
    HostEvent event(boolean self)
    {
        return new HostEvent(topic, payload, from, panel, self);
    }
}
