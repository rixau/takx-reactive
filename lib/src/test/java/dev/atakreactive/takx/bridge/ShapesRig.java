package dev.atakreactive.takx.bridge;

import java.util.Map;

/**
 * A bridge on a {@link FakeShapesHost} and its {@link FakeMapItemsHost}, attached to a fake panel, for the shapes
 * tests (#48). The test thread plays the JavaFX thread; writes queue to the real EDT ({@link #settle}).
 */
final class ShapesRig
{
    static final String PLUGIN = MapItemsRig.PLUGIN;
    static final String OTHER = MapItemsRig.OTHER;

    final FakeMapItemsHost map;
    final FakeShapesHost shapes;
    final FakeScheduler scheduler = new FakeScheduler();
    final FakeTarget target = new FakeTarget();
    final BridgeContext ctx;
    final TakxBridge bridge;

    ShapesRig()
    {
        this(new FakeShapesHost(new FakeMapItemsHost()), PLUGIN);
    }

    /** Another bridge (another panel or plugin) on the same map. */
    ShapesRig(FakeShapesHost shapes, String owner)
    {
        this.shapes = shapes;
        this.map = shapes.map;
        this.ctx = new BridgeContext(TakxServices.withFakes(null, Map.of(MapItemsHost.class, map, ShapesHost.class, shapes)),
                new BridgeCalls(5_000), scheduler);
        this.bridge = new TakxBridge(() -> "5.8.0", ctx);
        ctx.attach(owner, target, target);
    }

    /** Runs everything queued to the EDT and the posted JavaFX tasks (pending-create releases). */
    void settle() throws Exception
    {
        Edt.drain();
        target.runFx();
        Edt.drain();
    }
}
