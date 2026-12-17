package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.BridgeMethod;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code MapItemsBridge} (Reading map items, the item stream, item metadata, selection and map clicks; spec/contract/mapitems.yaml),
 * implemented by #46. Each method is a default method delegating to {@link MapItemsDomain}, for example
 * <pre>{@code
 * default String getMapItemsSnapshot(...) { return Domains.of(this).mapItems.getMapItemsSnapshot(...); }
 * }</pre>
 * and the method's name leaves {@link MapItemsDomain#PENDING}. Until a method is added here the page doesn't see it,
 * so the SDK reports it missing (#25) and the Test page skips its checks.
 * <p>
 * Public so the runtime can call its {@code @BridgeMethod} methods, the only ones the page sees (#187); only {@link TakxBridge} implements it
 * (#44).
 */
public interface MapItemsBridge
{
    @BridgeMethod
    default String getMapItemsSnapshot()
    {
        return Domains.of(this).mapItems.getMapItemsSnapshot();
    }

    @BridgeMethod
    default String getMapItem(String uid)
    {
        return Domains.of(this).mapItems.getMapItem(uid);
    }

    @BridgeMethod
    default String getPluginMarkers()
    {
        return Domains.of(this).mapItems.getPluginMarkers();
    }

    @BridgeMethod
    default void startMapItemStream()
    {
        Domains.of(this).mapItems.startMapItemStream();
    }

    @BridgeMethod
    default void stopMapItemStream()
    {
        Domains.of(this).mapItems.stopMapItemStream();
    }

    @BridgeMethod
    default String setItemMeta(String uid, String key, String value)
    {
        return Domains.of(this).mapItems.setItemMeta(uid, key, value);
    }

    @BridgeMethod
    default String setItemMetaDouble(String uid, String key, double value)
    {
        return Domains.of(this).mapItems.setItemMetaDouble(uid, key, value);
    }

    @BridgeMethod
    default String setItemMetaBool(String uid, String key, boolean value)
    {
        return Domains.of(this).mapItems.setItemMetaBool(uid, key, value);
    }

    @BridgeMethod
    default String getItemMeta(String uid, String key)
    {
        return Domains.of(this).mapItems.getItemMeta(uid, key);
    }
}
