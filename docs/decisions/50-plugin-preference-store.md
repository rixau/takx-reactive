# Plugin preferences: a node per plugin in TAKX's user preferences, saved with them, watched with java.util.prefs listeners

**Decision:**

### 1. Where a plugin's preferences live
- **The store** is the node `takx-reactive/<plugin id>/preferences` of TAKX's **user** preferences. That is
  `IUserPreferenceManager.node(entry)`, under TAKX's user root `/rx/user`.
  - The plugin id is the panel's owner (`ReactivePanel.builder(owner, …)`, `[a-z0-9._-]{1,64}`), so it is always one
    valid node name.
  - All panels of one plugin share the store.
  - `PreferencesStore` (lib, public) names it. Plugin Java code uses TAKX's own API on the node it returns.
- **Isolation.** The page's three methods reach only that node:
  - Not TAKX's own keys, not another plugin's node, and not the sibling `takx-reactive/<plugin id>/bridge`. That node
    is reserved for the bridge's own bookkeeping (BHV-TX-11's owned uids, should #48 need them), so no page key can
    collide with it.
  - **Keys are never paths.** TAKX's `MemoryPreferences.get` reads an absent key that contains `/` as a node path,
    absolute when it starts with `/`. So `getPreference("/rx/user/…")` through a plain `get` would read TAKX's or
    another plugin's keys. The bridge reads a scalar only if the key is in the node's own `keys()`, and a set only
    for a valid child name, without creating nodes.
  - Java code in the same JVM can still reach any node: this is isolation by construction for pages and an
    accident guard for plugins, not a sandbox.
- **Persistence.** TAKX saves user preferences (`exportSubtree` of `/rx/user` to the instance user preferences file)
  with the project and at a normal exit, and loads them at start. The plugin's node is part of that tree, so it
  persists across TAKX restarts with no file of our own.
  - So a crash doesn't lose page writes, the bridge also calls `IUserPreferenceManager.savePreferences()` once,
    1 s after the last applied write (one-shot timer on the EDT).
  - That save also writes any other user preference TAKX hasn't saved yet. TAKX would do the same at its next
    save; this only makes it earlier.
  - Verified in TAKX by `--runs 2`: run 1 sets a session-specific value and waits for it in the file; run 2 reads it
    back.

### 2. Values (BHV-HO-37)
- **TAKX stores every preference as text.**
  - `put(entry|key, boolean)` stores `"true"`/`"false"`. `put(…, Number)` stores `String.valueOf`: `42`,
    `9000000000`, `1.5`, `1.0E10`.
  - These are exactly BHV-HO-37's strings, so a scalar reads back as stored, and there is no "String getter on a
    non-string" case.
- **TAKX has no string-set type.** Its only collection form is `PreferencesNode.putAsValues`: a child node with
  keys `0`, `1`, …. The bridge reads such a child node, named by the key, as a JSON array (codec-built). A scalar wins
  over a node of the same name, and `removePreference` removes both.
- **The typed helper.** `ExampleChecksBridge.writeTypedPreferences` writes the Test page's typed keys exactly so:
  `put(key, true)`, `put(key, 42)`, `put(key, 9000000000L)`, `put(key, 1.5f)`, and `node(key).putAsValues({"a"})`.
  Its `clear` removes them.

### 3. What the store can't hold is refused
- java.util.prefs limits keys to 80 characters and values to 8192, and rejects U+0000.
- TAKX saves the tree as XML 1.0. Checked with JDK 21 and TAKX's `MemoryPreferences`:
  - a value with a control character other than tab/LF/CR, or a lone surrogate, makes `exportSubtree` throw an
    `AssertionError`, which TAKX's `savePreferences` doesn't catch;
  - U+FFFE/U+FFFF export, but the next load fails, and TAKX then restores the user preferences from its defaults.
  - So one page write could break or wipe the user's TAKX preferences.
- `setPreference` therefore returns `'false'` for such a key or value: validated on the JavaFX thread, nothing
  queued. `removePreference` of such a key is `'true'`, since it can't be there.
- Everything else round-trips, including `"`, `\`, newlines, `</script>`, U+2028/U+2029 and emoji
  (`PreferencesValuesTest` checks the boundary against the JDK's own export and parse).

### 4. `preferenceChanged`: java.util.prefs listeners, not `IPreferenceEntryChangeListener`
- `IPreferenceManager`'s change listeners only fire for `IPreferenceManager.put(entry, …)`.
  - `UserPreferenceManager.put` throws for any entry that isn't one of TAKX's `UserPreferenceEntry` values, after
    storing it (it maps the entry to a CDI qualifier with `UserPreferenceEntry.valueOf`).
  - The listeners miss writes through `PreferencesNode`, which is how plugin code writes a node.
- **What the bridge uses instead:** `PreferenceChangeListener` and `NodeChangeListener` on the store's
  `java.util.prefs` node (reached through `PreferencesNode`'s protected `rootNode`), and on each string-set child.
  These see every writer: the page, another panel of the plugin, its Java code, TAKX.
- **One listener per bridge.**
  - It is attached on the EDT when a page loads.
  - Every store access re-resolves the node and moves the listener if TAKX replaced the node (a reload from file).
  - It is removed on destroy.
- **New set nodes.** java.util.prefs announces a new child node only if the backing store says the node is new, and
  TAKX's `MemoryPreferences` never does. So a 500 ms EDT scan of the store's child names finds new set nodes (a few
  names compared; cancelled on destroy).
- **Sending.**
  - Scalars are sent with the event's new value, `null` on removal.
  - Set changes are re-read on the EDT, after the writer's EDT task, so a set is never sent half-written.
  - Payloads are codec-built (BHV-TX-03).
  - Not subscription-gated. Skipped while paused: the runtime would drop the event, and `usePreference` re-reads on
    `dropDownVisible true`.

**Context:** #50 (Phase 3), spec `preferences.yaml`, BHV-HO-37/38/39. Hand-offs from #43: the store is owned by the
plugin, `'false'` only when the store is unavailable (amended here), keep a namespace free for BHV-TX-11. TAKX's
preference classes were read with `javap` and decompiled (`APreferenceManager`, `UserPreferenceManager`,
`PreferenceManager`, `PreferencesNode`, `PreferenceUtils`, `MemoryPreferences`).

**Options considered:**
- *TAKX's program preferences (`IProgramPreferenceManager`).* Its `put` works for custom entries, but it is
  installation-wide program configuration, merged with system properties and environment variables on read. A
  page's settings are the user's.
- *A preferences file of our own per plugin* (e.g. under the plugin's data folder). Full control over format and
  limits. Rejected: plugin Java code and TAKX couldn't use TAKX's API on the same store, and the typed values would
  be ours, not TAKX's.
- *Writing through `IUserPreferenceManager.put` with an entry per key.* Rejected: it throws for non-TAKX entries,
  and it splits keys at `/` into node paths (so `//` in a key throws).
- *Escaping keys and values into storable text.* Lifts the limits, but plugin code reading the node with TAKX's API
  would see escaped text. Refusing is simpler and visible (`'false'`).
- *A typed string set stored as a JSON string.* Then it isn't typed, and nothing distinguishes it from a string
  value.
- *Not saving from the bridge* (rely on TAKX's save at exit). Rejected: a crash would lose every page write since
  the last project save.

**Consequences:**
- **Behaviour changes from atak-reactive** (parity `behaviour` entries):
  - the store is per plugin;
  - `setPreference` refuses text over the limits or outside XML 1.0;
  - a string set is a node of values;
  - writes are accepted, not applied.
- **Spec amended:** `preferences.yaml`, and BHV-HO-37/38/39 TAKX notes. New fixture cases: `setPreference` "key too
  long" and "text the store can't hold", `removePreference` "key the store can't hold".
- **New public API:** `PreferencesStore` (`path`, `node`, and the constants `ROOT`, `STORE`, `RESERVED`), so plugin
  code finds its store.
- **Events are asynchronous** (java.util.prefs' event thread, then the JavaFX queue), as in atak-reactive. A page
  can get an earlier write's event after a later read. The first TAKX run showed it: the Test page's checks run back
  to back without yielding to the JavaFX queue, so `preference-changed-event` and `preference-hostile-event` saw the
  event of the previous check's write to the same key. `collect` in `testPage.ts` now waits for each key's latest
  event to carry the expected value.
- **For #48:** the `bridge` node beside the store is free for the owned-uid list (BHV-TX-11).
- **Reversible.** Moving the store means migrating saved values. The user preferences file holds a page's values in
  plain text, so a page shouldn't store secrets there (neither did atak-reactive's SharedPreferences).

**Made by:** implementer agent, #50.
