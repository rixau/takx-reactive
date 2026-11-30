package dev.atakreactive.takx.example.perf;

/**
 * One row of the native panel: the fields the React Perf page's map item list shows (title, position, type), read
 * from the map item when its change is seen, as the bridge serializes an item when it sees the change.
 * {@code seenAtMs} is the wall clock at that moment (the native panel's "listener" stage of the latency probe).
 */
public record NativeRow(String uid, String title, String type, Double lat, Double lng, long seenAtMs)
{
    /** The send time a latency-probe title ({@code LAT-<epoch ms>}) carries, or 0 for any other title. */
    public long probeSent()
    {
        return LatencyTitle.sent(title);
    }
}
