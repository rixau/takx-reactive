package dev.atakreactive.takx.example;

import gov.takx.api.configuration.IProgramEnvironment;

/**
 * A do-nothing bridge with every {@code NativeBridge} feature method (sdk/src/types/bridge.ts), for
 * {@code HeadlessChecks}' {@code test-page-stub-bridge} check (#32, review rounds 1 and 2). Reads return plausible,
 * non-fallback constants (a self fix, a map centre, a group, a non-dd coordinate format, an item, a preference
 * value), writes say "true" and change nothing. Run against it, every Test page check except
 * {@link HeadlessChecks#STUB_MAY_PASS} must fail or skip: so no check can pass on a value a bridge simply returns,
 * only on ground truth ({@link dev.atakreactive.takx.example.truth.TakxTruth}, or a unique value written and read back).
 * A named public class: WebKit only calls public classes, and TAKX's Jandex indexer refuses anonymous classes
 * declared in lambdas.
 */
public final class StubFeatureBridge extends ExampleBridge
{
    private static final String ITEM = "{\"uid\":\"stub-item\",\"type\":\"a-f-G\",\"title\":\"Stub\",\"lat\":5,\"lng\":6,"
            + "\"alt\":null,\"visible\":true,\"group\":null,\"callsign\":\"Stub\",\"team\":\"Cyan\",\"speed\":0,\"bearing\":0,"
            + "\"remarks\":\"\",\"how\":\"h-e\",\"editable\":true,\"movable\":true,\"iconUri\":\"stub.png\","
            + "\"points\":[{\"lat\":5,\"lng\":6},{\"lat\":5.1,\"lng\":6},{\"lat\":5,\"lng\":6.1}],\"closed\":true,"
            + "\"radius\":500,\"width\":400,\"length\":200,\"angle\":30}";

    StubFeatureBridge(IProgramEnvironment env)
    {
        super(env);
    }

    /**
     * The stub inherits TakxBridge's real event streams, so it must not let the page subscribe to a feature event:
     * otherwise TAKX's real selfLocationChanged would reach the stub's page (#45, found in TAKX).
     */
    static final java.util.Set<String> STUBBED_EVENTS = java.util.Set.of("selfLocationChanged");

    @Override
    public void subscribe(String event)
    {
        if (!STUBBED_EVENTS.contains(event)) super.subscribe(event);
    }

    // Location and camera
    public String getSelfLocation() { return "{\"lat\":1,\"lng\":2,\"alt\":10,\"bearing\":0,\"speed\":0}"; }
    public String getMapCenter() { return "{\"lat\":3,\"lng\":4}"; }
    public void panTo(double lat, double lng, double zoom) { }
    // Markers and map items
    public String addMarker(String optionsJson) { return "stub-marker"; }
    public String updateMarker(String uid, String optionsJson) { return "true"; }
    public String removeMarker(String uid) { return "true"; }
    public String setMarkerIcon(String uid, String optionsJson) { return "true"; }
    public String getMapItemsSnapshot() { return "[" + ITEM + "]"; }
    public String getMapItem(String uid) { return ITEM; }
    public String getPluginMarkers() { return "[" + ITEM + "]"; }
    public void startMapItemStream() { }
    public void stopMapItemStream() { }
    public String setItemMeta(String uid, String key, String value) { return "true"; }
    public String setItemMetaDouble(String uid, String key, double value) { return "true"; }
    public String setItemMetaBool(String uid, String key, boolean value) { return "true"; }
    public String getItemMeta(String uid, String key) { return "stub-value"; }
    // Map groups
    public String getMapGroups() { return "[{\"name\":\"StubGroup\",\"childGroups\":[],\"itemCount\":1}]"; }
    public String createMapGroup(String name, String parent) { return "true"; }
    public String removeMapGroup(String name) { return "true"; }
    public String setGroupVisible(String name, String visible) { return "true"; }
    // Preferences
    public String getPreference(String key) { return "stub-value"; }
    public String setPreference(String key, String value) { return "true"; }
    public String removePreference(String key) { return "true"; }
    // Shapes
    public String addShape(String optionsJson) { return "stub-shape"; }
    public String addCircle(String optionsJson) { return "stub-circle"; }
    public String addEllipse(String optionsJson) { return "stub-ellipse"; }
    public String addRectangle(String optionsJson) { return "stub-rectangle"; }
    public String updateShape(String uid, String optionsJson) { return "true"; }
    public String removeShape(String uid) { return "true"; }
    public String getPluginShapes() { return "[" + ITEM + "]"; }
    // CoT
    public void startCotStream() { }
    public void stopCotStream() { }
    public String sendCot(String cotJson, String dispatch) { return "true"; }
    public String sendCotToContacts(String cotJson, String contactUidsJson) { return "true"; }
    // Coordinates (the SDK does these in TypeScript; still in NativeBridge)
    public String toMGRS(double lat, double lng) { return "31U DQ 48251 11932"; }
    public String toUTM(double lat, double lng) { return "31U 448251 5411932"; }
    public String fromMGRS(String mgrs) { return "{\"lat\":48.8566,\"lng\":2.3522}"; }
    public String fromUTM(String utm) { return "{\"lat\":48.8566,\"lng\":2.3522}"; }
    public String getCoordinateFormat() { return "utm"; }
    public String formatCoordinate(double lat, double lng) { return "31U 448251 5411932"; }
    public String distanceTo(double lat1, double lng1, double lat2, double lng2) { return "{\"distance\":1000,\"bearing\":90}"; }
    // Panel
    public void closeDropdown() { }
    // Host event bus
    public String publishHostEvent(String topic, String payloadJson) { return "true"; }
    public void subscribeHostEvent(String topic) { }
    public void unsubscribeHostEvent(String topic) { }
}
