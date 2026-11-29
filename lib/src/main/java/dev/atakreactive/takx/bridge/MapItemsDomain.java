package dev.atakreactive.takx.bridge;

import java.util.List;

/**
 * Reading map items, the item stream, item metadata, selection and map clicks: the implementation behind {@link MapItemsBridge} (spec/contract/mapitems.yaml), owned by #46.
 * WebKit calls it on the JavaFX thread through the interface's default methods. It reaches TAKX and the page only
 * through {@link BridgeContext}: {@code ctx.calls} for reads and writes, {@code ctx.services} for TAKX services,
 * {@code ctx.events} and {@code ctx.refcountedStream}/{@code subscribedStream} for events, {@link Ownership}
 * for the owner tag.
 */
final class MapItemsDomain
{
    /**
     * {@code bridge.ts} methods and events of this domain not implemented yet. #46 empties it; ContractTest fails
     * on a method or event that is neither implemented nor listed, and on a listed one that is implemented.
     */
    static final Pending PENDING = new Pending(List.of("getMapItemsSnapshot", "getMapItem", "getPluginMarkers", "startMapItemStream", "stopMapItemStream", "setItemMeta", "setItemMetaDouble", "setItemMetaBool", "getItemMeta"),
            List.of("mapItemsChanged", "itemSelected", "mapClick", "mapLongPress"));
    /** Events this domain emits (a name moves here from {@link #PENDING}). */
    static final List<String> EVENTS = List.of();

    @SuppressWarnings({"unused", "FieldCanBeLocal"}) // #46 uses it
    private final BridgeContext ctx;

    MapItemsDomain(BridgeContext ctx)
    {
        this.ctx = ctx;
    }
}
