package dev.atakreactive.takx.bridge;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code PreferencesBridge} (the plugin's preference store;
 * spec/contract/preferences.yaml), implemented by #50. Each is a default method delegating to
 * {@link PreferencesDomain}. Where the store lives: {@link PreferencesStore}.
 * <p>
 * Public only because WebKit calls methods declared in public types; only {@link TakxBridge} implements it
 * (docs/decisions/44-bridge-split.md).
 */
public interface PreferencesBridge
{
    /** The value of {@code key} in the plugin's store as a string (BHV-HO-37), or {@code 'null'} when absent. */
    default String getPreference(String key)
    {
        return Domains.of(this).preferences.getPreference(key);
    }

    /** Stores {@code value}: {@code 'true'} when accepted (queued), {@code 'false'} when it can't be stored. */
    default String setPreference(String key, String value)
    {
        return Domains.of(this).preferences.setPreference(key, value);
    }

    /** Removes {@code key}: {@code 'true'} when accepted, also for a missing key. */
    default String removePreference(String key)
    {
        return Domains.of(this).preferences.removePreference(key);
    }
}
