package dev.atakreactive.takx.runtime;

/**
 * One event on the host event bus, as a Java listener ({@link HostEventListener}) gets it: the same fields a page's
 * {@code HostEvent} has (docs/decisions/30-host-event-bus.md).
 *
 * @param topic       {@code <namespace>/<name>}
 * @param payloadJson the payload as canonical JSON text ({@code null} when none was given is the text {@code "null"});
 *                    {@link #payload()} parses it
 * @param from        the publisher's plugin id, stamped by the runtime
 * @param panel       the publishing panel's name, or null when plugin Java code published it
 * @param self        true when the receiving {@link HostEvents} handle published it itself
 */
public record HostEvent(String topic, String payloadJson, String from, String panel, boolean self)
{
    /** The payload as plain Java values ({@link Json#parse}: null, Boolean, Double, String, List, Map). */
    public Object payload()
    {
        return Json.parse(payloadJson);
    }
}
