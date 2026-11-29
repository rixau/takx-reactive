package dev.atakreactive.takx.bridge;

import java.util.List;

/**
 * A domain's {@code bridge.ts} methods and {@code AtakEventMap} events that aren't implemented yet (#44's contract
 * test, rixau/atak-reactive#12). Kept in the domain's own file so each Phase 3 ticket edits only its own list.
 */
record Pending(List<String> methods, List<String> events)
{
    /** Nothing pending. */
    static final Pending NONE = new Pending(List.of(), List.of());

    Pending
    {
        methods = List.copyOf(methods);
        events = List.copyOf(events);
    }
}
