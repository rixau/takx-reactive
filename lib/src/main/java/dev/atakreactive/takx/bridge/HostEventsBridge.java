package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.BridgeMethod;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code HostEventsBridge}: the host event bus
 * (#30; spec/contract/hostevents.yaml), implemented by #51. Each is a default method
 * delegating to {@link HostEventsDomain}, which hands the call to the runtime's bus as this bridge's panel.
 * <p>
 * Public so the runtime can call its {@code @BridgeMethod} methods, the only ones the page sees (#187); only {@link TakxBridge} implements it
 * (#44).
 */
public interface HostEventsBridge
{
    /**
     * Publishes {@code payloadJson} (one JSON value) on {@code topic} as this panel. {@code 'true'}, or
     * {@code 'refused:<reason>'} (topic, namespace, reserved, size, payload, rate, bytes). Never throws.
     */
    @BridgeMethod
    default String publishHostEvent(String topic, String payloadJson)
    {
        return Domains.of(this).hostEvents.publishHostEvent(topic, payloadJson);
    }

    /** This page receives {@code topic} until it unsubscribes or reloads. Idempotent; never throws. */
    @BridgeMethod
    default void subscribeHostEvent(String topic)
    {
        Domains.of(this).hostEvents.subscribeHostEvent(topic);
    }

    /** This page stops receiving {@code topic}. Idempotent; never throws. */
    @BridgeMethod
    default void unsubscribeHostEvent(String topic)
    {
        Domains.of(this).hostEvents.unsubscribeHostEvent(topic);
    }
}
