package dev.atakreactive.takx.runtime;

/**
 * Receives host events in an app plugin's Java code ({@link HostEvents#subscribe}). Called on the EDT, through
 * {@code SwingUtilities.invokeLater}, because TAKX's APIs are EDT-bound. It must not wait on the JavaFX thread. What
 * it throws is logged with the plugin id and doesn't stop delivery to anyone else.
 */
@FunctionalInterface
public interface HostEventListener
{
    void onHostEvent(HostEvent event);
}
