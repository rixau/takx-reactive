package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.BridgeMethod;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code MapGroupsBridge} (map groups on TAKX's Explorer;
 * spec/contract/mapgroups.yaml), implemented by #47 (a partial mapping with
 * recorded differences). Each method is a default method delegating to {@link MapGroupsDomain}.
 * <p>
 * Public so the runtime can call its {@code @BridgeMethod} methods, the only ones the page sees (#187); only {@link TakxBridge} implements it
 * (#44).
 */
public interface MapGroupsBridge
{
    /** {@code getMapGroups()}: JSON {@code MapGroupData[]}, TAKX's Explorer tree sorted by name; {@code '[]'} on error. */
    @BridgeMethod
    default String getMapGroups()
    {
        return Domains.of(this).mapGroups.getMapGroups();
    }

    /** {@code createMapGroup(name, parentName)}: {@code 'true'} (queued) or {@code 'false'}; a non-empty parent is refused. */
    @BridgeMethod
    default String createMapGroup(String name, String parentName)
    {
        return Domains.of(this).mapGroups.createMapGroup(name, parentName);
    }

    /** {@code removeMapGroup(name)}: {@code 'true'} for a group this plugin created (queued), else {@code 'false'}. */
    @BridgeMethod
    default String removeMapGroup(String name)
    {
        return Domains.of(this).mapGroups.removeMapGroup(name);
    }

    /** {@code setGroupVisible(name, visible)}: {@code 'true'} when a group matched (queued), else {@code 'false'}. */
    @BridgeMethod
    default String setGroupVisible(String name, String visible)
    {
        return Domains.of(this).mapGroups.setGroupVisible(name, visible);
    }
}
