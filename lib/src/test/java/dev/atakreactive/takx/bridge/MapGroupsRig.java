package dev.atakreactive.takx.bridge;

import java.util.Map;

/**
 * A bridge on a {@link FakeMapGroupsHost}, attached to a fake panel, for the map groups tests (#47). The test thread
 * plays the JavaFX thread; writes queue to the real EDT ({@link #settle}).
 */
final class MapGroupsRig
{
    static final String PLUGIN = "this-plugin";
    static final String OTHER = "other-plugin";

    final FakeMapGroupsHost host;
    final FakeTarget target = new FakeTarget();
    final BridgeContext ctx;
    final TakxBridge bridge;

    MapGroupsRig()
    {
        this(new FakeMapGroupsHost(), PLUGIN);
    }

    /** Another bridge (another panel, a later TAKX run, or another plugin) on the same Explorer and preferences. */
    MapGroupsRig(FakeMapGroupsHost host, String owner)
    {
        this.host = host;
        this.ctx = new BridgeContext(TakxServices.withFakes(null, Map.of(MapGroupsHost.class, host)), new BridgeCalls(5_000),
                new FakeScheduler());
        this.bridge = new TakxBridge(() -> "5.8.0", ctx);
        ctx.attach(owner, target, target);
    }

    /** Runs everything queued to the EDT and the posted JavaFX tasks (pending-name releases). */
    void settle() throws Exception
    {
        Edt.drain();
        target.runFx();
        Edt.drain();
    }

    /** Creates {@code name} at the root through the bridge and applies it. */
    FakeMapGroupsHost.Group create(String name) throws Exception
    {
        if (!"true".equals(bridge.createMapGroup(name, ""))) throw new AssertionError("createMapGroup(" + name + ") refused");
        settle();
        for (java.util.Map.Entry<String, String> e : host.owned(ctx.owner()).entrySet())
        {
            if (name.equals(host.name(e.getKey()))) return host.byKey(e.getKey());
        }
        throw new AssertionError(name + " not created");
    }

    /** The panel is destroyed (BHV-TX-10). */
    void destroy() throws Exception
    {
        Edt.run(ctx::panelDestroyed);
        settle();
    }
}
