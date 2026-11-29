# Shapes on TAKX 5.8: created through the map object manager, stamped in our own initializer

**Decision:**

### 1. How `add*` creates, and ownership (BHV-TX-11)
- **Not through `IShapeService.create*MapObject`.** From `cfr` on TAKX 5.8's `client-5.8.0.jar`
  (`gov.takx.core.shapes.ShapeService.initAndAddShape`):
  - It isn't create-only: it throws `ShapeAlreadyExistsException` only for a name its own service holds, and
    otherwise returns whatever `IMapObjectManager.getOrCreateMapObject` finds under the key.
  - It forces the uid: `MapObjectSpec.builder("gov.takx.TOOL", <type>, prefix + name).uid(prefix + name)`. The
    prefix depends on which service instance CDI hands the plugin (`""` for the core one, `_app_<family/type>_` for an
    app plugin's), so a caller's uid could only be kept by naming the shape after it, and the title would be lost.
  - Its `ShapeOptions` initializer does run only for a new object, so it could carry the stamp; the uid problem
    remains.
- **What the bridge does instead** is what `initAndAddShape` does, through the manager:
  `IMapObjectManager.getOrCreateMapObject(MapObjectSpec.builder("gov.takx.TOOL", <Polygon|Polyline|Circle|Ellipse|Rectangle>,
  "takx-reactive-" + UUID).uid(<caller's uid>).name(<title>).location(..).cotType(..).initializer(stamp).build())`.
  - TAKX builds the shape map object (`AShapeMapObject`) with an empty model of the type.
  - The initializer (`ShapesTakx.SetUp`, wrapped by `Ownership.StampingInitializer`) does what the shape service's
    initializer does: it sets the model's key if it has none (the map object's own empty model already carries
    it, and TAKX throws `'key' may not be changed`, found in the first TAKX session) and `published = false`. Then it sets geometry, colours, line width
    and editability through the map object's own `IMutable*` setters, and stamps `takx-reactive.owner`.
  - Only API types are used (`gov.takx.api.mapobject.IShape*MapObject`), no `gov.takx.dataservices` classes.
- **No adoption residual.** TAKX runs the initializer only in `constructMapObject`, for a freshly built object. The
  unit id is random, so the key is new. If the returned object isn't the one the initializer stamped, the create is
  refused, nothing is stamped and the uid is released. This is the same rule as #46's markers, so BHV-TX-11's
  shape-identity-check residual doesn't arise.
- **Duplicate uids (BHV-GE-05), as #46 §2.** TAKX keys map objects by `family/type/unitId`, not by uid, so it would
  happily build a second object with a uid already on the map. The bridge refuses with a read hop (`'null'`). The
  create task checks again and creates nothing if the uid has appeared. **Residual:** another thread can create an
  object with the same uid between that check and the create call, inside the one EDT task. Both then exist, and only
  the bridge's carries the tag, so nothing is adopted. This needs a plugin creating off the EDT at that moment.
- **Pending creates.** The bridge's pending-create set is shared with markers (#44, #46). Only a uid this bridge
  accepted as a *shape* create takes the pending path ("answer `'true'` now, queue behind the create"); any other uid
  goes through the read hop. Found in TAKX: `removeShape` on a marker created in the same JS task answered `'true'`.
- `updateShape`/`removeShape` resolve the shape carrying this plugin's tag, check it in the read hop for the answer,
  and check again in the applying EDT task (`BridgeCalls.guardedWrite`). A marker (even this plugin's), another
  plugin's shape, a TAKX user's shape, a malformed tag or an unknown uid gives `'false'`. Delete is
  `IMapObjectManager.deleteMapObject`, which is what `IShapeService.deleteShape` calls (that method only knows its
  own service's shapes).
- `getPluginShapes` lists every shape map object carrying the tag, so archived shapes from before a restart are
  listed and acted on again.

### 2. Option mapping
| Option | TAKX |
|---|---|
| `addShape` `closed` (default true) | map object type `Polygon` (`IShapePolygonMapObject`), else `Polyline` (`IShapePathMapObject`); CoT type `u-d-f` |
| `addCircle` | type `Circle`, `setRadius`, `setRingCount`; CoT type `u-d-c-c` |
| `addEllipse` | type `Ellipse`, `setOrientation(angle)`, `setAxes(width / 2, length / 2)`; CoT type `u-d-c-e` |
| `addRectangle` | type `Rectangle`, `setVertices(4 corners)` (TAKX derives centre, width, height and orientation from them); CoT type `u-d-r` |
| `points` | `RaptorLocation(lat, lng[, alt])`; `alt` is kept for polygons and polylines, while rectangle corners and circle/ellipse centres are 2-D (BHV-GE-04) |
| `title` | the map object's name; on update, `setTitle` (name, title and TAKX's `shapeName` meta) |
| `strokeColor` / `fillColor` | `setLineColor` / `setFillColor` with the alpha; read back as `#AARRGGBB` |
| `strokeWeight` | `setLineWidth` (default 1; finite, not negative) |
| `editable` | `setEditable` and `setAllowDrag` |
| `archive: false` | `MapObjectOption.NoPersistence` in the spec's options |
| CoT types | the ones TAKX's own importers use (`PolyShapeImporter`, `CircleImporter`, `EllipseImporter`, `RectangleImporter`) |

### 3. The ellipse convention (BHV-GE-08, atak-reactive's open question)
TAKX's ellipse is a centre, `semiMajorAxis`, `semiMinorAxis` and `orientation`
(`ShapeUtils.getEllipseLocations`). The semi-major axis points at bearing `orientation + 90°` and the semi-minor axis
at bearing `orientation`; the names don't require major ≥ minor. So:
- **`width` = 2 × semi-major**: the extent across, east–west at angle 0.
- **`length` = 2 × semi-minor**: the extent along `angle`, north–south at angle 0.
- **`angle` = `orientation`**, in degrees clockwise from north.

#46's serializer already reads it this way. The Test page checks both sides against TAKX's own values.

### 4. What TAKX can't express (recorded, with parity `behaviour` entries)
- **Vertex minimums.** A polygon needs at least 3 points and a polyline 2 (`Polygon`/`Polyline.getMinVertexCount`).
  The spec only says "non-empty", so `addShape` with fewer returns `'null'`, and an update with fewer returns
  `'false'`.
- **`closed` on `updateShape`** is validated and not applied. A polygon and a polyline are different map object
  types in TAKX, and changing one into the other would mean a new object, a new identity and a new stamp.
- **`rings`** must be a whole number from 1 to 25 (`IRingedShape.MIN/MAX_RING_COUNT`), or the call fails.
- **Rectangle corners** are kept as given (`setVertices`). TAKX derives its centre, size and orientation from them, so
  a non-rectangular quadrilateral is drawn as given, and its width and height are TAKX's estimate.
- **No child map group** for rectangles (atak-reactive's ATAK-only side effect).
- Shapes are created unpublished (`published = false`), as TAKX's own shape service does. Publishing to the network
  is the user's choice in TAKX.

### 5. Lifecycle (BHV-TX-10, BHV-GE-38)
`destroy()` removes the non-archived shapes created through that panel, each only if it still carries the tag.
Archived shapes stay, still owned by the plugin. A page reload removes nothing.

### 6. Verified in TAKX
- The Test page's shape checks compare what the SDK sees with TAKX's own view of the object, through
  `TakxTruth.shape(uid)` and the example's `exampleChecks.shapeTruth`: kind, owner tag, title, colours, vertex count,
  radius and rings, and the semi-axes and orientation.
- New checks:
  - `update-shape-all-or-nothing`;
  - `shape-duplicate-uid`;
  - `shape-invalid-refused`;
  - `remove-shape-refuses-marker`;
  - `shape-foreign-refused`: a circle TAKX builds without the bridge (`TakxTruth.addForeignShape`, the shape
    service's way, no tag) is refused by `updateShape`/`removeShape` and not listed.
- **Restart (`--runs 2`).** Run 1's `shape-archived-for-takx-restart` creates an archived and a non-archived circle
  and retitles the archived one. Run 2's `shape-archived-survived-takx-restart` requires that:
  - TAKX reloaded the archived circle with its owner tag, the new title and its radius;
  - the non-archived one is gone;
  - `getPluginShapes` lists the archived circle, and `updateShape` and `removeShape` act on it.

  This answers BHV-TX-11's question: TAKX persists item meta with an archived shape, so no preference-node fallback
  is needed.
- These two restart checks call the bridge from the example's check thread, as `preference-saved-for-takx-restart`
  does, not from the JavaFX thread.

**Context:** #48 (Phase 3), on #44's bridge split, #46's map items and BHV-TX-11 as merged in #56 (hand-offs from
#43/#54 on the ticket). TAKX facts from `javap` and `cfr` on TAKX 5.8's `platform-5.8.0.jar` and `client-5.8.0.jar`:
`ShapeService`, `ShapeServiceFactory`, `AShapeMapObject`, `gov.takx.dataservices.shapes.*`, `ShapeUtils`,
`CircleImporter`.

**Options considered:**
- *`IShapeService.create*MapObject` with an identity check by key and `IMapObjectPersist.findMapObject`, recording
  the check-then-create residual* (BHV-TX-11's second option). Rejected: the manager route closes that residual, and
  the shape service can't keep a caller's uid.
- *`create*MapObject` with the stamp in `ShapeOptions`' initializer.* Rejected for the uid and title reasons in §1.
- *Building `gov.takx.dataservices.shapes.Circle` etc. and `setAssociatedShape`, exactly as the shape service does.*
  Rejected: those are implementation classes. The map object already builds an empty model of its type, and its API
  setters write through to it.
- *Recreating a shape to honour `closed` on update.* Rejected: it changes the object's identity and needs a second
  stamp, for a key atak-reactive callers rarely send.
- *Accepting 1–2 point polygons by padding.* Rejected: it would draw something the caller didn't ask for.

**Consequences:**
- Parity `behaviour` entries: `addShape`, `addCircle`, `addEllipse`, `addRectangle`, `updateShape`, `removeShape`,
  `getPluginShapes`.
- `ShapesHost` is the shapes seam (`ShapesTakx` in TAKX, `FakeShapesHost` in JUnit). Lookups, serialization and the
  stream refresh go through #46's `MapItemsHost`. #46's `MapItemsTakx.readShape` already serializes these shapes
  correctly, so it is unchanged.
- Reversible: switching to `IShapeService` later changes no signature.

**Made by:** implementer agent, #48.
