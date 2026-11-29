package dev.atakreactive.takx.bridge;

import gov.tak.api.maps.MapItem;

import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Fake {@link MapItem}s for JUnit: a uid and string meta, nothing else. */
final class FakeItems
{
    private FakeItems()
    {
    }

    /** A fake item; {@code meta} is live (the test can read and change it). */
    static MapItem item(String uid, Map<String, String> meta)
    {
        return (MapItem) Proxy.newProxyInstance(MapItem.class.getClassLoader(), new Class<?>[] {MapItem.class},
                (proxy, m, args) -> switch (m.getName())
                {
                    case "getUid" -> uid;
                    case "getMetaString" -> meta.getOrDefault((String) args[0], java.util.Objects.requireNonNull((String) args[1], "'param1' must not be null (as TAKX)"));
                    case "setMetaString" -> {
                        meta.put((String) args[0], (String) args[1]);
                        yield null;
                    }
                    case "hasMetaValue" -> meta.containsKey((String) args[0]);
                    case "toString" -> "FakeItem(" + uid + ")";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    static MapItem item(String uid)
    {
        return item(uid, new ConcurrentHashMap<>());
    }
}
