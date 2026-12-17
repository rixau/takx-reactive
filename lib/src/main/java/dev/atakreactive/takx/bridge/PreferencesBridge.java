package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.BridgeMethod;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code PreferencesBridge} (the plugin's preference store;
 * spec/contract/preferences.yaml), implemented by #50. Each is a default method delegating to
 * {@link PreferencesDomain}. Where the store lives: {@link PreferencesStore}.
 * <p>
 * Public so the runtime can call its {@code @BridgeMethod} methods, the only ones the page sees (#187); only {@link TakxBridge} implements it
 * (#44).
 */
public interface PreferencesBridge
{
    /** The value of {@code key} in the plugin's store as a string (BHV-HO-37), or {@code 'null'} when absent. */
    @BridgeMethod
    default String getPreference(String key)
    {
        return Domains.of(this).preferences.getPreference(key);
    }

    /** Stores {@code value}: {@code 'true'} when accepted (queued), {@code 'false'} when it can't be stored. */
    @BridgeMethod
    default String setPreference(String key, String value)
    {
        return Domains.of(this).preferences.setPreference(key, value);
    }

    /** Removes {@code key}: {@code 'true'} when accepted, also for a missing key. */
    @BridgeMethod
    default String removePreference(String key)
    {
        return Domains.of(this).preferences.removePreference(key);
    }
}
