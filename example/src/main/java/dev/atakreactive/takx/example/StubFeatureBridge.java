package dev.atakreactive.takx.example;

import gov.takx.api.configuration.IProgramEnvironment;

/**
 * A do-nothing Phase 3 bridge for {@code HeadlessChecks}' {@code test-page-stub-bridge} check (#32, review round 1):
 * the reads return empty or default values and the writes say "true" and change nothing. The Test page run against
 * it must not pass any check of a stubbed feature, which proves the checks compare against ground truth (Java's
 * values, or a unique value written and read back), not against what a bridge or a hook's fallback returns.
 * A named public class: WebKit only calls public classes, and TAKX's Jandex indexer refuses anonymous classes
 * declared in lambdas.
 */
public final class StubFeatureBridge extends ExampleBridge
{
    StubFeatureBridge(IProgramEnvironment env)
    {
        super(env);
    }

    public String getSelfLocation() { return "null"; }
    public String getMapCenter() { return "{\"lat\":0,\"lng\":0}"; }
    public void panTo(double lat, double lng, double zoom) { }
    public String getMapGroups() { return "[]"; }
    public String createMapGroup(String name, String parent) { return "true"; }
    public String removeMapGroup(String name) { return "true"; }
    public String setGroupVisible(String name, String visible) { return "true"; }
    public String getCoordinateFormat() { return "dd"; }
    public String addMarker(String optionsJson) { return "stub-marker"; }
    public String updateMarker(String uid, String optionsJson) { return "true"; }
    public String removeMarker(String uid) { return "true"; }
    public String getMapItem(String uid) { return "null"; }
    public String getMapItemsSnapshot() { return "[]"; }
    public void startMapItemStream() { }
    public void stopMapItemStream() { }
    public String setItemMeta(String uid, String key, String value) { return "true"; }
    public String getItemMeta(String uid, String key) { return "null"; }
    public String getPreference(String key) { return "null"; }
    public String setPreference(String key, String value) { return "true"; }
    public String removePreference(String key) { return "true"; }
}
