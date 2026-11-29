package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.prefs.BackingStoreException;
import java.util.prefs.Preferences;

/**
 * How a preference crosses the bridge (spec BHV-HO-37), and what the store can hold. One converter for
 * {@code getPreference}, {@code usePreference} and {@code preferenceChanged}, as atak-reactive's
 * {@code PreferenceValues}.
 * <p>
 * TAKX keeps every preference as text (java.util.prefs): {@code IPreferenceManager.put}/{@code PreferencesNode.put}
 * store a boolean as {@code "true"}/{@code "false"}, an int or long in decimal and a float or double as
 * {@code String.valueOf}, which are exactly BHV-HO-37's strings, so a scalar reads back as stored. A string set has
 * no scalar form in TAKX; its form is a child node of values ({@code PreferencesNode.putAsValues}: keys
 * {@code "0"}, {@code "1"}, ...), which reads as a JSON array string built by the codec. A scalar wins over a child
 * node of the same name.
 * <p>
 * Text the store can't hold ({@link #storable}) is refused: java.util.prefs limits keys to 80 characters and values
 * to 8192, and TAKX saves user preferences as XML, where a control character, a lone surrogate or U+FFFE/U+FFFF
 * makes the save throw (or the next load fail and reset the user's preferences to TAKX's defaults).
 */
final class PreferencesValues
{
    private PreferencesValues()
    {
    }

    /**
     * The value of {@code key} in {@code store} as the page sees it: the scalar as stored, else a string-set child
     * node as a JSON array, else null (absent). Never creates a node, and never treats {@code /} in a key as a path
     * (java.util.prefs' {@code get} would, reaching outside the store). Caller's thread (java.util.prefs locks).
     */
    static String read(Preferences store, String key) throws BackingStoreException
    {
        if (key == null) return null;
        if (Arrays.asList(store.keys()).contains(key)) return store.get(key, null);
        if (isChildName(key) && store.nodeExists(key)) return setJson(store.node(key));
        return null;
    }

    /** A string-set node's values in index order, as a JSON array string. */
    static String setJson(Preferences set) throws BackingStoreException
    {
        final List<String> keys = new ArrayList<>(Arrays.asList(set.keys()));
        keys.sort(Comparator.comparingLong(PreferencesValues::index).thenComparing(Comparator.naturalOrder()));
        final List<String> values = new ArrayList<>(keys.size());
        for (String k : keys)
        {
            final String v = set.get(k, null);
            if (v != null) values.add(v);
        }
        return Json.encode(values);
    }

    /** {@code putAsValues}' keys are 0, 1, ...; anything else sorts after them, by name. */
    private static long index(String k)
    {
        try
        {
            final long n = Long.parseLong(k);
            return n >= 0 ? n : Long.MAX_VALUE;
        } catch (NumberFormatException e)
        {
            return Long.MAX_VALUE;
        }
    }

    /**
     * Whether {@code key} can also name a child node (a string set): not empty, no {@code /}, at most 80 chars, and
     * text the store can hold.
     */
    static boolean isChildName(String key)
    {
        return !key.isEmpty() && key.indexOf('/') < 0 && key.length() <= Preferences.MAX_NAME_LENGTH && storable(key);
    }

    /** Why {@code key} can't be stored, or null if it can. */
    static String keyProblem(String key)
    {
        if (key == null) return "no key";
        if (key.length() > Preferences.MAX_KEY_LENGTH) return "key longer than " + Preferences.MAX_KEY_LENGTH + " characters";
        return storable(key) ? null : "key has a character TAKX's preference file can't hold";
    }

    /** Why {@code value} can't be stored, or null if it can. */
    static String valueProblem(String value)
    {
        if (value == null) return "no value";
        if (value.length() > Preferences.MAX_VALUE_LENGTH)
        {
            return "value longer than " + Preferences.MAX_VALUE_LENGTH + " characters";
        }
        return storable(value) ? null : "value has a character TAKX's preference file can't hold";
    }

    /**
     * Whether every character of {@code s} is an XML 1.0 {@code Char}: tab, newline, carriage return,
     * U+0020–U+D7FF, U+E000–U+FFFD, or a supplementary character written as a valid surrogate pair.
     */
    static boolean storable(String s)
    {
        for (int i = 0; i < s.length(); i++)
        {
            final char c = s.charAt(i);
            if (c == '\t' || c == '\n' || c == '\r') continue;
            if (c < 0x20 || c == 0xFFFE || c == 0xFFFF) return false;
            if (Character.isHighSurrogate(c))
            {
                if (i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1)))
                {
                    i++;
                    continue;
                }
                return false;
            }
            if (Character.isLowSurrogate(c)) return false;
        }
        return true;
    }

    /** The {@code preferenceChanged} payload {@code {key, value}}, codec-built (BHV-TX-03); {@code value} null on removal. */
    static String changedPayload(String key, String value)
    {
        return Json.obj().string("key", key).nullableString("value", value).text();
    }
}
