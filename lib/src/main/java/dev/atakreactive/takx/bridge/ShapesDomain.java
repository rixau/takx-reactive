package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import gov.tak.api.maps.MapItem;
import gov.takx.api.mapobject.IMapObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Shapes: polylines and polygons, circles, ellipses, rectangles (the plugin's own, BHV-TX-11): the implementation
 * behind {@link ShapesBridge} (spec/contract/shapes.yaml), owned by #48. Decisions: docs/decisions/48-shapes-on-takx.md.
 * <ul>
 * <li>Each {@code add*} validates on the JavaFX thread ({@link ShapeArgs}), answers the uid at once and creates on the
 * EDT ({@link BridgeCalls#create}). A caller's uid already on the map is refused with a read hop; the create task
 * checks again and creates and stamps nothing if the uid appeared meanwhile. The shape is built with
 * {@code IMapObjectManager.getOrCreateMapObject} and TAKX's shape setup reproduced in the initializer, which stamps
 * the owner tag ({@link Ownership.StampingInitializer}); TAKX runs it only for a new object, so a create whose
 * initializer didn't run is refused. Never adopts.</li>
 * <li>{@code updateShape} and {@code removeShape} act only on a shape carrying this plugin's tag, re-checked in the
 * applying EDT task ({@link BridgeCalls#guardedWrite}); a marker, route, another plugin's or TAKX's shape answers
 * {@code 'false'}. {@code updateShape} validates every present key first, all or nothing (BHV-GE-12).</li>
 * <li>{@code getPluginShapes} lists every shape carrying the tag, so archived shapes from before a restart are the
 * plugin's again (BHV-GE-14).</li>
 * <li>Non-archived shapes created through this panel are removed when it is destroyed, each only if it still carries
 * the tag; archived ones stay (BHV-TX-10, BHV-GE-38).</li>
 * </ul>
 */
final class ShapesDomain
{
    /**
     * {@code bridge.ts} methods and events of this domain not implemented yet. #48 empties it; ContractTest fails
     * on a method or event that is neither implemented nor listed, and on a listed one that is implemented.
     */
    static final Pending PENDING = Pending.NONE;
    /** Events this domain emits (a name moves here from {@link #PENDING}). */
    static final List<String> EVENTS = List.of();

    private final BridgeContext ctx;
    /** Non-archived shapes created through this panel and not removed through it: what destroy() removes. EDT only. */
    private final Set<String> createdHere = new LinkedHashSet<>();
    /** The kind of each shape this bridge accepted a create of, for an update while it is pending. JavaFX thread. */
    private final Map<String, String> acceptedKinds = new HashMap<>();

    ShapesDomain(BridgeContext ctx)
    {
        this.ctx = ctx;
        ctx.onDestroyed(new RemoveCreated(this));
    }

    private MapItemsHost items()
    {
        return MapItemsHost.of(ctx);
    }

    private ShapesHost shapes()
    {
        return ShapesHost.of(ctx);
    }

    // --- creates

    /** Parses one create's options. */
    @FunctionalInterface
    interface Parser
    {
        ShapesHost.ShapeSpec parse(Map<String, Object> options);
    }

    String addShape(String optionsJson)
    {
        return create("addShape", optionsJson, ShapeArgs::shape);
    }

    String addCircle(String optionsJson)
    {
        return create("addCircle", optionsJson, ShapeArgs::circle);
    }

    String addEllipse(String optionsJson)
    {
        return create("addEllipse", optionsJson, ShapeArgs::ellipse);
    }

    String addRectangle(String optionsJson)
    {
        return create("addRectangle", optionsJson, ShapeArgs::rectangle);
    }

    private String create(String method, String optionsJson, Parser parser)
    {
        return ctx.calls.create(method, ctx.pendingCreates, () -> {
            final ShapesHost.ShapeSpec spec = parser.parse(JsonArgs.object(optionsJson));
            if (spec.uid == null)
            {
                spec.uid = UUID.randomUUID().toString();
            } else
            {
                final String uid = spec.uid;
                // BHV-GE-05: a uid already on the map, or one whose create is in flight, is refused.
                if (ctx.pendingCreates.contains(uid)) throw new BridgeCalls.InvalidInput("a create of " + uid + " is in flight");
                final Boolean taken = ctx.calls.read(method, () -> items().byUid(uid) != null, Boolean.TRUE);
                if (taken) throw new BridgeCalls.InvalidInput("uid " + uid + " is already on the map");
            }
            acceptedKinds.put(spec.uid, spec.kind);
            return new BridgeCalls.Create(spec.uid, new CreateShape(this, method, spec));
        });
    }

    /** The EDT side of a create. A named class (Jandex). */
    static final class CreateShape implements BridgeCalls.EdtCreate
    {
        private final ShapesDomain d;
        private final String method;
        private final ShapesHost.ShapeSpec spec;

        CreateShape(ShapesDomain d, String method, ShapesHost.ShapeSpec spec)
        {
            this.d = d;
            this.method = method;
            this.spec = spec;
        }

        @Override
        public boolean create()
        {
            try
            {
                return createNow();
            } finally
            {
                // Applied, refused or failed: forget the kind on the JavaFX thread, posted before BridgeCalls posts the
                // pending release (FIFO), so a later create of the uid (a marker) is never taken for this shape.
                d.ctx.events.postToFx(new ForgetKind(d, spec.uid));
            }
        }

        private boolean createNow()
        {
            final String owner = d.ctx.owner();
            if (owner == null || d.ctx.isDestroyed()) return false;
            // Check again in the creating task (BHV-TX-11): if the uid appeared, create and stamp nothing.
            if (d.items().byUid(spec.uid) != null)
            {
                TakxBridge.log.info("[takx-reactive] {}: {} appeared on the map before the create ran; nothing created", method, spec.uid);
                return false;
            }
            final ShapesHost host = d.shapes();
            final Ownership.StampingInitializer stamp = new Ownership.StampingInitializer(owner, host.setUp(spec));
            final IMapObject made = host.create(spec, stamp);
            if (made == null) return false; // TAKX failed to create it (logged by the host)
            if (!stamp.createdNew(made))
            {
                TakxBridge.log.info("[takx-reactive] {}: TAKX returned an existing object for {}; refused, nothing stamped", method, spec.uid);
                return false;
            }
            if (!spec.archive) d.createdHere.add(spec.uid);
            return true;
        }
    }

    /** Drops a uid's accepted kind once its create has run. A named class (Jandex). JavaFX thread. */
    static final class ForgetKind implements Runnable
    {
        private final ShapesDomain d;
        private final String uid;

        ForgetKind(ShapesDomain d, String uid)
        {
            this.d = d;
            this.uid = uid;
        }

        @Override
        public void run()
        {
            d.acceptedKinds.remove(uid);
        }
    }

    /** Uids whose shape create is accepted and hasn't run (tests). JavaFX thread. */
    int acceptedKindsSize()
    {
        return acceptedKinds.size();
    }

    // --- updateShape

    /**
     * Whether {@code uid} is a shape create this bridge accepted that hasn't run yet. The bridge's pending set is shared
     * with markers (#46), so a pending marker uid must not take the "answer 'true' now" path of a shape write: it
     * goes through the read hop and answers from the map ('false': not a shape). JavaFX thread.
     */
    private boolean isPendingShape(String uid)
    {
        return uid != null && acceptedKinds.containsKey(uid) && ctx.pendingCreates.contains(uid);
    }

    /**
     * A guarded write on {@code uid} ({@link BridgeCalls#guardedWrite}): for this bridge's own pending shape create,
     * answered now and queued behind the create; for anything else, decided by the read hop. JavaFX thread.
     */
    private String guarded(String method, String uid, BridgeCalls.VoidBody validate, BridgeCalls.EdtRead<MapItem> resolve,
            Predicate<MapItem> allowed, BridgeCalls.Act<MapItem> act)
    {
        if (isPendingShape(uid)) return ctx.calls.guardedWrite(method, ctx.pendingCreates, uid, validate, resolve, allowed, act);
        return ctx.calls.guardedWrite(method, validate, resolve, allowed, act);
    }


    String updateShape(String uid, String optionsJson)
    {
        final String owner = ctx.owner();
        final ShapeChangeHolder parsed = new ShapeChangeHolder();
        return guarded("updateShape", uid, () -> {
            JsonArgs.nonEmpty("uid", uid);
            if (owner == null) throw new BridgeCalls.InvalidInput("no panel yet");
            parsed.change = ShapeArgs.change(JsonArgs.object(optionsJson));
            // A create still pending: its kind is known here, so a corner count that can't fit answers 'false' now.
            if (isPendingShape(uid) && !parsed.change.fits(acceptedKinds.get(uid)))
            {
                throw new BridgeCalls.InvalidInput("points don't fit a " + acceptedKinds.get(uid));
            }
        }, () -> ownedShape(uid, owner), new Fits(this, owner, parsed), m -> {
            shapes().apply(m, parsed.change);
            items().touch(m);
        });
    }

    /** The parsed change, filled by the validation step (JavaFX thread) and read by the EDT task queued after it. */
    static final class ShapeChangeHolder
    {
        volatile ShapesHost.ShapeChange change;
    }

    /** The guard of updateShape: the shape is ours and the change fits its kind. A named class (Jandex). */
    static final class Fits implements Predicate<MapItem>
    {
        private final ShapesDomain d;
        private final Predicate<MapItem> ours;
        private final ShapeChangeHolder parsed;

        Fits(ShapesDomain d, String owner, ShapeChangeHolder parsed)
        {
            this.d = d;
            this.ours = Ownership.ownedBy(owner);
            this.parsed = parsed;
        }

        @Override
        public boolean test(MapItem m)
        {
            return ours.test(m) && parsed.change != null && parsed.change.fits(d.shapes().kind(m));
        }
    }

    // --- removeShape

    String removeShape(String uid)
    {
        final String owner = ctx.owner();
        final Predicate<MapItem> ours = Ownership.ownedBy(owner);
        final String answer = guarded("removeShape", uid, () -> {
            JsonArgs.nonEmpty("uid", uid);
            if (owner == null) throw new BridgeCalls.InvalidInput("no panel yet");
        }, () -> ownedShape(uid, owner), ours, m -> {
            shapes().delete(m);
            createdHere.remove(uid);
        });
        // A removed uid is no longer a pending shape of ours: a later write on it goes through the read hop (queued
        // behind the create and this removal), which answers from the map.
        if (uid != null) acceptedKinds.remove(uid);
        return answer;
    }

    // --- getPluginShapes

    String getPluginShapes()
    {
        final String owner = ctx.owner();
        if (owner == null) return "[]";
        return ctx.calls.read("getPluginShapes", () -> {
            final MapItemsHost h = items();
            final ShapesHost s = shapes();
            final List<Object> out = new ArrayList<>();
            for (MapItem i : h.items())
            {
                try
                {
                    if (s.kind(i) == null || !Ownership.isOwnedBy(i, owner)) continue;
                    out.add(MapItemSerializer.toObj(h.read(i)));
                } catch (RuntimeException e)
                {
                    TakxBridge.log.warn("[takx-reactive] getPluginShapes: skipping {}: it failed to serialize", i, e);
                }
            }
            return Json.encode(out);
        }, "[]");
    }

    /** The shape with {@code uid} carrying {@code owner}'s tag, or null. EDT. */
    private MapItem ownedShape(String uid, String owner)
    {
        final ShapesHost s = shapes();
        for (MapItem i : items().items())
        {
            if (uid.equals(i.getUid()) && s.kind(i) != null && Ownership.isOwnedBy(i, owner)) return i;
        }
        return null;
    }

    /** destroy(): removes this panel's non-archived shapes, each only if it still carries the tag (BHV-TX-10). EDT. */
    void removeCreated()
    {
        final String owner = ctx.owner();
        if (owner == null || createdHere.isEmpty()) return;
        final List<String> uids = new ArrayList<>(createdHere);
        createdHere.clear();
        for (String uid : uids)
        {
            try
            {
                final MapItem m = ownedShape(uid, owner);
                if (m != null) shapes().delete(m);
            } catch (RuntimeException e)
            {
                TakxBridge.log.warn("[takx-reactive] destroy: removing shape {} failed", uid, e);
            }
        }
    }

    /** Non-archived uids created through this panel (tests). EDT. */
    Set<String> createdHere()
    {
        return Set.copyOf(createdHere);
    }

    /** The destroy hook. A named class (Jandex). */
    static final class RemoveCreated implements Runnable
    {
        private final ShapesDomain d;

        RemoveCreated(ShapesDomain d)
        {
            this.d = d;
        }

        @Override
        public void run()
        {
            d.removeCreated();
        }
    }
}
