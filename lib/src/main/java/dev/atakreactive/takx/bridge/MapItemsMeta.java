package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;
import gov.tak.api.util.AttributeSet;

/**
 * {@code getItemMeta} by the stored type (BHV-MI-17): asks the item's {@link AttributeSet} (the store every
 * {@code MapItem.getMeta*}/{@code setMeta*} default uses; TAKX 5.8's {@code MapObject} returns its own set and no
 * concrete class overrides {@code getAttributeSet()}) for the key's value type, then calls the matching getter, so it
 * never calls a getter of the wrong type. Its own class because {@link AttributeSet} only loads inside TAKX.
 */
final class MapItemsMeta
{
    private MapItemsMeta()
    {
    }

    /**
     * The value as text: String as is; Double/Float as Java's {@code toString}; Integer/Long in decimal; Boolean
     * {@code true}/{@code false}. Null when the key is absent or holds anything else (arrays, blobs, nested sets).
     */
    static String text(MapItem item, String key)
    {
        final AttributeSet set = item.getAttributeSet();
        if (set == null) return null;
        final Class<?> t = set.getAttributeValueType(key);
        return text(t, item, key);
    }

    /** {@link #text} for a known stored type (JUnit drives this with fakes). */
    static String text(Class<?> t, MapItem item, String key)
    {
        if (t == null) return null;
        if (t == String.class) return item.getMetaString(key, ""); // TAKX refuses a null default
        if (t == Double.class || t == Float.class) return Double.toString(item.getMetaDouble(key, Double.NaN));
        if (t == Integer.class) return Integer.toString(item.getMetaInteger(key, 0));
        if (t == Long.class) return Long.toString(item.getMetaLong(key, 0L));
        if (t == Boolean.class) return Boolean.toString(item.getMetaBoolean(key, false));
        return null;
    }
}
