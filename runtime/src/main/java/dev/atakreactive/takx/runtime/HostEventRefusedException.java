package dev.atakreactive.takx.runtime;

/**
 * {@link HostEvents#publish} refused an event: the Java counterpart of the SDK's {@code HostEventRefusedError}.
 * {@link #reason()} is one of the bridge's refusal reasons ({@code topic}, {@code namespace}, {@code reserved},
 * {@code size}, {@code payload}).
 */
public final class HostEventRefusedException extends IllegalArgumentException
{
    private final String topic;
    private final String reason;

    HostEventRefusedException(String topic, String reason)
    {
        super("host event " + HostEventRules.forLog(topic, HostEventRules.MAX_TOPIC_LENGTH) + " refused: " + reason
                + " (docs/decisions/30-host-event-bus.md)");
        this.topic = topic;
        this.reason = reason;
    }

    /** The topic as given. */
    public String topic()
    {
        return topic;
    }

    /** Why: {@code topic}, {@code namespace}, {@code reserved}, {@code size} or {@code payload}. */
    public String reason()
    {
        return reason;
    }
}
