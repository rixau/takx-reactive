package dev.atakreactive.takx.bridge;

import java.util.List;

/**
 * One instance of each bridge domain, per {@link TakxBridge} (#44, docs/decisions/44-bridge-split.md). The JS methods
 * are default methods of the public per-domain interfaces {@code TakxBridge} implements; each delegates through
 * {@link #of} to its domain here. Every domain already exists, so a Phase 3 ticket adds methods to its own interface
 * and domain class and touches no line here.
 */
final class Domains
{
    /** A {@code bridge.ts} interface, the Java interface carrying its JS methods, its domain class and spec file. */
    record Entry(String tsInterface, Class<?> javaInterface, Class<?> domainClass, String contract)
    {
    }

    /** Every {@code NativeBridge} domain. Core's methods are {@link TakxBridge}'s own. */
    static final List<Entry> ALL = List.of(
            new Entry("CoreBridge", CoreBridge.class, TakxBridge.class, "core.yaml"),
            new Entry("LocationBridge", LocationBridge.class, LocationDomain.class, "location.yaml"),
            new Entry("CoordsBridge", CoordsBridge.class, CoordsDomain.class, "coords.yaml"),
            new Entry("MarkersBridge", MarkersBridge.class, MarkersDomain.class, "markers.yaml"),
            new Entry("MapItemsBridge", MapItemsBridge.class, MapItemsDomain.class, "mapitems.yaml"),
            new Entry("MapGroupsBridge", MapGroupsBridge.class, MapGroupsDomain.class, "mapgroups.yaml"),
            new Entry("PreferencesBridge", PreferencesBridge.class, PreferencesDomain.class, "preferences.yaml"),
            new Entry("ShapesBridge", ShapesBridge.class, ShapesDomain.class, "shapes.yaml"),
            new Entry("CotBridge", CotBridge.class, CotDomain.class, "cot.yaml"),
            new Entry("DropdownBridge", DropdownBridge.class, DropdownDomain.class, "dropdown.yaml"),
            new Entry("HostEventsBridge", HostEventsBridge.class, HostEventsDomain.class, "hostevents.yaml"));

    final LocationDomain location;
    final CoordsDomain coords;
    final MarkersDomain markers;
    final MapItemsDomain mapItems;
    final MapGroupsDomain mapGroups;
    final PreferencesDomain preferences;
    final ShapesDomain shapes;
    final CotDomain cot;
    final DropdownDomain dropdown;
    final HostEventsDomain hostEvents;

    Domains(BridgeContext ctx)
    {
        location = new LocationDomain(ctx);
        coords = new CoordsDomain(ctx);
        markers = new MarkersDomain(ctx);
        mapItems = new MapItemsDomain(ctx);
        mapGroups = new MapGroupsDomain(ctx);
        preferences = new PreferencesDomain(ctx);
        shapes = new ShapesDomain(ctx);
        cot = new CotDomain(ctx);
        dropdown = new DropdownDomain(ctx);
        hostEvents = new HostEventsDomain(ctx);
    }

    /** The domains of {@code bridge}, which is always a {@link TakxBridge} (only it implements the interfaces). */
    static Domains of(Object bridge)
    {
        return ((TakxBridge) bridge).domains;
    }
}
