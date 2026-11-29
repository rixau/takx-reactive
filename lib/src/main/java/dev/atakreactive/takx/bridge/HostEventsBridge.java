package dev.atakreactive.takx.bridge;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code HostEventsBridge}: the host event bus
 * (docs/decisions/30-host-event-bus.md; spec/contract/hostevents.yaml), implemented by #51. Each is a default method
 * delegating to {@link HostEventsDomain}, which hands the call to the runtime's bus as this bridge's panel.
 * <p>
 * Public only because WebKit calls methods declared in public types; only {@link TakxBridge} implements it
 * (docs/decisions/44-bridge-split.md).
 */
public interface HostEventsBridge
{
    /**
     * Publishes {@code payloadJson} (one JSON value) on {@code topic} as this panel. {@code 'true'}, or
     * {@code 'refused:<reason>'} (topic, namespace, reserved, size, payload, rate, bytes). Never throws.
     */
    default String publishHostEvent(String topic, String payloadJson)
    {
        return Domains.of(this).hostEvents.publishHostEvent(topic, payloadJson);
    }

    /** This page receives {@code topic} until it unsubscribes or reloads. Idempotent; never throws. */
    default void subscribeHostEvent(String topic)
    {
        Domains.of(this).hostEvents.subscribeHostEvent(topic);
    }

    /** This page stops receiving {@code topic}. Idempotent; never throws. */
    default void unsubscribeHostEvent(String topic)
    {
        Domains.of(this).hostEvents.unsubscribeHostEvent(topic);
    }
}
