package dev.atakreactive.takx.javafx;

/**
 * A recipient in the host's event routing table (#302, {@link TakxJavaFx#subscribeHostEvent}): a page or a plugin's
 * Java listener, in any runtime copy. It gets envelopes another copy already validated (topic, namespace, size, strict
 * parse, rate limits: spec/behavior/hostevents.md BHV-HE-01..03, 06); the host only routes them.
 * <p>
 * Implemented by runtime copies, so this interface only ever gains {@code default} methods.
 */
@FunctionalInterface
public interface HostEventSubscriber
{
    /**
     * Queues delivery of one event and returns at once (BHV-HE-04): called on the publishing thread, which must never
     * wait. A subscriber that throws is logged and skipped; the other subscribers still get the event.
     *
     * @param topic   the exact topic subscribed to
     * @param payload the canonical, script-safe JSON text of the payload (BHV-HE-03)
     * @param from    the publisher's plugin id, or {@code takx}
     * @param panel   the publishing panel's name, or null for a plugin's Java code
     * @param source  the publisher, by identity only: {@code self} is true for the recipient that is this object
     */
    void deliver(String topic, String payload, String from, String panel, Object source);
}
