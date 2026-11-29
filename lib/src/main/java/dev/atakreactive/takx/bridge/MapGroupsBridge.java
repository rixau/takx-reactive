package dev.atakreactive.takx.bridge;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code MapGroupsBridge} (map groups on TAKX's Explorer;
 * spec/contract/mapgroups.yaml), implemented by #47 (docs/decisions/47-map-groups-spike.md: a partial mapping with
 * recorded differences). Each method is a default method delegating to {@link MapGroupsDomain}.
 * <p>
 * Public only because WebKit calls methods declared in public types; only {@link TakxBridge} implements it
 * (docs/decisions/44-bridge-split.md).
 */
public interface MapGroupsBridge
{
    /** {@code getMapGroups()}: JSON {@code MapGroupData[]}, TAKX's Explorer tree sorted by name; {@code '[]'} on error. */
    default String getMapGroups()
    {
        return Domains.of(this).mapGroups.getMapGroups();
    }

    /** {@code createMapGroup(name, parentName)}: {@code 'true'} (queued) or {@code 'false'}; a non-empty parent is refused. */
    default String createMapGroup(String name, String parentName)
    {
        return Domains.of(this).mapGroups.createMapGroup(name, parentName);
    }

    /** {@code removeMapGroup(name)}: {@code 'true'} for a group this plugin created (queued), else {@code 'false'}. */
    default String removeMapGroup(String name)
    {
        return Domains.of(this).mapGroups.removeMapGroup(name);
    }

    /** {@code setGroupVisible(name, visible)}: {@code 'true'} when a group matched (queued), else {@code 'false'}. */
    default String setGroupVisible(String name, String visible)
    {
        return Domains.of(this).mapGroups.setGroupVisible(name, visible);
    }
}
