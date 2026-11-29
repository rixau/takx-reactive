package dev.atakreactive.takx.bridge;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code MapItemsBridge} (Reading map items, the item stream, item metadata, selection and map clicks; spec/contract/mapitems.yaml),
 * implemented by #46. Each method is a default method delegating to {@link MapItemsDomain}, for example
 * <pre>{@code
 * default String getMapItemsSnapshot(...) { return Domains.of(this).mapItems.getMapItemsSnapshot(...); }
 * }</pre>
 * and the method's name leaves {@link MapItemsDomain#PENDING}. Until a method is added here the page doesn't see it,
 * so the SDK reports it missing (docs/decisions/25-missing-bridge-methods.md) and the Test page skips its checks.
 * <p>
 * Public only because WebKit calls methods declared in public types; only {@link TakxBridge} implements it
 * (docs/decisions/44-bridge-split.md).
 */
public interface MapItemsBridge
{
    default String getMapItemsSnapshot()
    {
        return Domains.of(this).mapItems.getMapItemsSnapshot();
    }

    default String getMapItem(String uid)
    {
        return Domains.of(this).mapItems.getMapItem(uid);
    }

    default String getPluginMarkers()
    {
        return Domains.of(this).mapItems.getPluginMarkers();
    }

    default void startMapItemStream()
    {
        Domains.of(this).mapItems.startMapItemStream();
    }

    default void stopMapItemStream()
    {
        Domains.of(this).mapItems.stopMapItemStream();
    }

    default String setItemMeta(String uid, String key, String value)
    {
        return Domains.of(this).mapItems.setItemMeta(uid, key, value);
    }

    default String setItemMetaDouble(String uid, String key, double value)
    {
        return Domains.of(this).mapItems.setItemMetaDouble(uid, key, value);
    }

    default String setItemMetaBool(String uid, String key, boolean value)
    {
        return Domains.of(this).mapItems.setItemMetaBool(uid, key, value);
    }

    default String getItemMeta(String uid, String key)
    {
        return Domains.of(this).mapItems.getItemMeta(uid, key);
    }
}
