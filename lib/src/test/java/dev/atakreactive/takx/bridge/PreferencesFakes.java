package dev.atakreactive.takx.bridge;

import gov.takx.api.preferences.IPreferenceEntry;
import gov.takx.api.preferences.IUserPreferenceManager;
import gov.takx.platform.preferences.PreferencesNode;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.prefs.AbstractPreferences;
import java.util.prefs.Preferences;

import static org.junit.jupiter.api.Assertions.fail;

/** Test doubles for the preferences domain (#50): TAKX's in-memory preferences and its user preference manager. */
final class PreferencesFakes
{
    private PreferencesFakes()
    {
    }

    /**
     * An in-memory java.util.prefs tree like TAKX's {@code gov.takx.preferences.MemoryPreferences} (the factory TAKX
     * runs with), including its quirk: {@code get} of an absent key containing {@code /} reads that path instead,
     * absolute from the root when the key starts with {@code /}.
     */
    static final class MemoryPrefs extends AbstractPreferences
    {
        private final Map<String, String> values = new HashMap<>();

        MemoryPrefs()
        {
            super(null, "");
        }

        private MemoryPrefs(MemoryPrefs parent, String name)
        {
            super(parent, name);
        }

        @Override
        protected void putSpi(String key, String value)
        {
            values.put(key, value);
        }

        @Override
        protected String getSpi(String key)
        {
            if (values.containsKey(key)) return values.get(key);
            if (key.indexOf('/') >= 0)
            {
                final int slash = key.lastIndexOf('/');
                return ((MemoryPrefs) node(key.substring(0, slash))).values.get(key.substring(slash + 1));
            }
            return null;
        }

        @Override
        protected void removeSpi(String key)
        {
            values.remove(key);
        }

        @Override
        protected void removeNodeSpi()
        {
        }

        @Override
        protected String[] keysSpi()
        {
            return values.keySet().toArray(new String[0]);
        }

        @Override
        protected String[] childrenNamesSpi()
        {
            return new String[0];
        }

        @Override
        protected AbstractPreferences childSpi(String name)
        {
            return new MemoryPrefs(this, name);
        }

        @Override
        protected void syncSpi()
        {
        }

        @Override
        protected void flushSpi()
        {
        }
    }

    /**
     * TAKX's user preference manager over {@code userRoot} (TAKX's {@code /rx/user}): {@code node(entry)} is
     * {@code userRoot.node(entry.getKey())}, as in TAKX's {@code APreferenceManager}; {@code savePreferences} counts.
     * Everything else throws: the bridge must not use it.
     */
    static final class UserPrefs
    {
        final Preferences userRoot;
        final AtomicInteger saves = new AtomicInteger();
        final List<String> entryKeys = new ArrayList<>();
        final IUserPreferenceManager manager;

        UserPrefs(Preferences userRoot)
        {
            this.userRoot = userRoot;
            this.manager = (IUserPreferenceManager) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{IUserPreferenceManager.class}, (proxy, m, args) -> switch (m.getName())
                    {
                        case "node" -> {
                            final String key = ((IPreferenceEntry) args[0]).getKey();
                            entryKeys.add(key);
                            yield new PreferencesNode(this.userRoot.node(key));
                        }
                        case "savePreferences" -> {
                            saves.incrementAndGet();
                            yield true;
                        }
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        case "toString" -> "fake IUserPreferenceManager";
                        default -> throw new UnsupportedOperationException("the bridge must not call " + m.getName());
                    });
        }

        /** The plugin's store, as TAKX's API gives it to plugin code. */
        PreferencesNode store(String owner)
        {
            return PreferencesStore.node(manager, owner);
        }
    }

    /** A bridge on a fake panel, with (or without) TAKX's user preferences, after its first page load. */
    static final class Rig
    {
        final MemoryPrefs root = new MemoryPrefs();
        final Preferences userRoot = root.node("rx/user");
        final UserPrefs prefs = new UserPrefs(userRoot);
        final FakeTarget page = new FakeTarget();
        final FakeScheduler clock = new FakeScheduler();
        final BridgeContext ctx;
        final TakxBridge bridge;

        Rig(String owner) throws Exception
        {
            this(owner, true);
        }

        Rig(String owner, boolean withUserPreferences) throws Exception
        {
            ctx = new BridgeContext(TakxServices.withFakes(null, withUserPreferences
                    ? Map.of(IUserPreferenceManager.class, prefs.manager) : Map.of()), new BridgeCalls(2000), clock);
            bridge = new TakxBridge(() -> "5.8.0", ctx);
            ctx.attach(owner, page);
            ctx.pageLoading();
            Edt.drain();
        }

        /** Another plugin's bridge on the same TAKX (same user preferences). */
        Rig(Rig sameTakx, String owner) throws Exception
        {
            ctx = new BridgeContext(TakxServices.withFakes(null, Map.of(IUserPreferenceManager.class, sameTakx.prefs.manager)),
                    new BridgeCalls(2000), clock);
            bridge = new TakxBridge(() -> "5.8.0", ctx);
            ctx.attach(owner, page);
            ctx.pageLoading();
            Edt.drain();
        }

        /** The {@code preferenceChanged} payloads sent so far (and clears them). */
        List<String> events()
        {
            final List<String> out = new ArrayList<>();
            for (String s : page.deliver())
            {
                if (s.startsWith(PreferencesDomain.EVENT + " ")) out.add(s.substring(PreferencesDomain.EVENT.length() + 1));
            }
            return out;
        }

        /** Waits for a {@code preferenceChanged} payload equal to {@code json}; returns every payload seen. */
        List<String> awaitEvent(String json) throws Exception
        {
            final List<String> seen = new ArrayList<>();
            try
            {
                await("preferenceChanged " + json, () -> {
                    tick();
                    seen.addAll(events());
                    return seen.contains(json);
                });
            } catch (AssertionError e)
            {
                throw new AssertionError(e.getMessage() + "; seen " + seen, e);
            }
            return seen;
        }

        /** Runs the bridge's timers due within one store scan (on the EDT, where Swing timers run). */
        void tick()
        {
            try
            {
                Edt.run(() -> clock.advance(PreferencesDomain.CHILD_SCAN_MS));
            } catch (Exception e)
            {
                throw new IllegalStateException(e);
            }
        }
    }

    /** The plugin's store through TAKX's API, resolved on the EDT. */
    static PreferencesNode storeOnEdt(Rig rig, String owner) throws Exception
    {
        return Edt.call(() -> rig.prefs.store(owner));
    }

    /** Waits up to 5 s for {@code condition} (java.util.prefs delivers its events on its own thread). */
    static void await(String what, BooleanSupplier condition) throws Exception
    {
        final long end = System.nanoTime() + 5_000_000_000L;
        while (!condition.getAsBoolean())
        {
            if (System.nanoTime() > end) fail("timed out waiting for " + what);
            Edt.drain();
            Thread.sleep(5);
        }
    }
}
