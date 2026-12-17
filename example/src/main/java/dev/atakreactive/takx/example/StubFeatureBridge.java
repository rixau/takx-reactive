package dev.atakreactive.takx.example;

import dev.atakreactive.takx.runtime.BridgeMethod;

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
    @BridgeMethod
    public void subscribe(String event)
    {
        if (!STUBBED_EVENTS.contains(event)) super.subscribe(event);
    }

    // Location and camera
    @BridgeMethod
    public String getSelfLocation() { return "{\"lat\":1,\"lng\":2,\"alt\":10,\"bearing\":0,\"speed\":0}"; }
    @BridgeMethod
    public String getMapCenter() { return "{\"lat\":3,\"lng\":4}"; }
    @BridgeMethod
    public void panTo(double lat, double lng, double zoom) { }
    // Markers and map items
    @BridgeMethod
    public String addMarker(String optionsJson) { return "stub-marker"; }
    @BridgeMethod
    public String updateMarker(String uid, String optionsJson) { return "true"; }
    @BridgeMethod
    public String removeMarker(String uid) { return "true"; }
    @BridgeMethod
    public String setMarkerIcon(String uid, String optionsJson) { return "true"; }
    @BridgeMethod
    public String getMapItemsSnapshot() { return "[" + ITEM + "]"; }
    @BridgeMethod
    public String getMapItem(String uid) { return ITEM; }
    @BridgeMethod
    public String getPluginMarkers() { return "[" + ITEM + "]"; }
    @BridgeMethod
    public void startMapItemStream() { }
    @BridgeMethod
    public void stopMapItemStream() { }
    @BridgeMethod
    public String setItemMeta(String uid, String key, String value) { return "true"; }
    @BridgeMethod
    public String setItemMetaDouble(String uid, String key, double value) { return "true"; }
    @BridgeMethod
    public String setItemMetaBool(String uid, String key, boolean value) { return "true"; }
    @BridgeMethod
    public String getItemMeta(String uid, String key) { return "stub-value"; }
    // Map groups
    @BridgeMethod
    public String getMapGroups() { return "[{\"name\":\"StubGroup\",\"childGroups\":[],\"itemCount\":1}]"; }
    @BridgeMethod
    public String createMapGroup(String name, String parent) { return "true"; }
    @BridgeMethod
    public String removeMapGroup(String name) { return "true"; }
    @BridgeMethod
    public String setGroupVisible(String name, String visible) { return "true"; }
    // Preferences
    @BridgeMethod
    public String getPreference(String key) { return "stub-value"; }
    @BridgeMethod
    public String setPreference(String key, String value) { return "true"; }
    @BridgeMethod
    public String removePreference(String key) { return "true"; }
    // Shapes
    @BridgeMethod
    public String addShape(String optionsJson) { return "stub-shape"; }
    @BridgeMethod
    public String addCircle(String optionsJson) { return "stub-circle"; }
    @BridgeMethod
    public String addEllipse(String optionsJson) { return "stub-ellipse"; }
    @BridgeMethod
    public String addRectangle(String optionsJson) { return "stub-rectangle"; }
    @BridgeMethod
    public String updateShape(String uid, String optionsJson) { return "true"; }
    @BridgeMethod
    public String removeShape(String uid) { return "true"; }
    @BridgeMethod
    public String getPluginShapes() { return "[" + ITEM + "]"; }
    // CoT
    @BridgeMethod
    public void startCotStream() { }
    @BridgeMethod
    public void stopCotStream() { }
    @BridgeMethod
    public String sendCot(String cotJson, String dispatch) { return "true"; }
    @BridgeMethod
    public String sendCotToContacts(String cotJson, String contactUidsJson) { return "true"; }
    // Coordinates (the SDK does these in TypeScript; still in NativeBridge)
    @BridgeMethod
    public String toMGRS(double lat, double lng) { return "31U DQ 48251 11932"; }
    @BridgeMethod
    public String toUTM(double lat, double lng) { return "31U 448251 5411932"; }
    @BridgeMethod
    public String fromMGRS(String mgrs) { return "{\"lat\":48.8566,\"lng\":2.3522}"; }
    @BridgeMethod
    public String fromUTM(String utm) { return "{\"lat\":48.8566,\"lng\":2.3522}"; }
    @BridgeMethod
    public String getCoordinateFormat() { return "utm"; }
    @BridgeMethod
    public String formatCoordinate(double lat, double lng) { return "31U 448251 5411932"; }
    @BridgeMethod
    public String distanceTo(double lat1, double lng1, double lat2, double lng2) { return "{\"distance\":1000,\"bearing\":90}"; }
    // Panel
    @BridgeMethod
    public void closeDropdown() { }
    // Host event bus
    @BridgeMethod
    public String publishHostEvent(String topic, String payloadJson) { return "true"; }
    @BridgeMethod
    public void subscribeHostEvent(String topic) { }
    @BridgeMethod
    public void unsubscribeHostEvent(String topic) { }
}
