# Map groups on TAKX 5.8: a partial mapping with recorded differences (owner's choice)

**Decision:** the owner chose **option 2, the partial mapping**, over deferring map groups (relayed by the
orchestrator on #47 after the spike below). All four methods, `useMapGroups` and `MapGroupData` stay in 0.1.0 on
TAKX's Explorer, with these recorded differences:

1. **`getMapGroups`** lists the Explorer tree: the root's (`Home`'s) child groups (`Markers`, `Shapes`, `Groups`,
   `Apps`, ...) and their subtrees. Every level is sorted by name ignoring case, then name, then TAKX key, because
   TAKX's own order changes between runs. `itemCount` counts `IMapObjectExplorable` children only (map items
   directly in the group), so `Apps`' app entries don't count.
2. **`createMapGroup(name, parentName)`** makes a TAKX user group (`createManualGroup`), which TAKX lists under
   `Groups`. **Any non-empty `parentName` is refused with `'false'`** (picked over mapping it: TAKX user groups are
   flat, `getOrAddExplorableGroup` ignores its parent, and `addChild` leaves the Explorer inconsistent, so
   "mapped" could only mean "ignored"). `null` counts as `''`. `'false'` also for an empty name, a name over 8192
   characters (the preference value limit of the ownership record), and a name this plugin already owns or is
   creating (a pending set like `PendingCreates`). A same-named group of another plugin or the user doesn't count;
   TAKX allows duplicate names. The group is created with `setPersist(false)`: TAKX saves its Explorer state
   **before** it stops plugins at exit, so a saved group outlived the `destroy()` that removed it (BHV-TX-10) and
   came back after the restart with no owner (seen in TAKX, `--runs 2`). Unsaved, a group lives as long as the
   panel that made it, which is what BHV-TX-10 asks.
3. **Ownership (BHV-TX-11).** TAKX groups carry no owner or metadata (`getOwner()` is TAKX's controller), so the
   bridge records `<group key> = <name>` in the plugin's reserved node `takx-reactive/<plugin id>/bridge/mapGroups`
   (#50's sibling of the page store, never visible to the page) and saves TAKX's user preferences right after.
   The record is by plugin id and survives TAKX restarts, so any panel of the plugin can remove the group. Since
   the groups themselves aren't saved (item 2), a record can only outlive its group (a TAKX crash, or the user
   deleting it); such a record is not ownership: a recorded key no longer in TAKX is ignored and dropped on the
   next create of any name (`forgetGone` drops every recorded key no longer in TAKX). `map-group-gone-after-takx-restart` (`--runs 2`) checks in TAKX that run 1's group
   doesn't come back, and that the name can be created, is owned and removed again.
4. **`removeMapGroup`** removes only a live group in that record, from any open panel of the plugin. It is a guarded
   write: the read hop answers, and the EDT task resolves the record and the group again and acts in that task, so
   a group that appeared meanwhile is never removed. A remove right after a create queues behind it.
   **Names after a user rename (review round 1).** TAKX user groups are user-editable (Edit group dialog,
   `IUserExplorableGroup.setDisplayName`). Ownership is the group's key, and every name the page passes is matched
   against TAKX's **current** display name, never the recorded one. After the user renames the plugin's `Ops` to
   `Mine`, `Mine` is still the plugin's group (`removeMapGroup('Mine')` and `setGroupVisible('Mine', ...)` act on
   it, `createMapGroup('Mine')` is refused), and the old name `Ops` names nothing of the plugin's
   (`removeMapGroup('Ops')` is `'false'`, `createMapGroup('Ops')` is accepted). Picked over `setEditable(false)`,
   which would take renaming away from the user. The recorded name is only informational.
   **A create that runs after `destroy()`** (accepted before, queued behind it) creates nothing, as markers do
   (review round 1), so no group outlives its panel.
5. **`setGroupVisible`** matches this plugin's group of that name first, then the first group of that name in
   `getMapGroups`' order. TAKX groups have no visibility (`supportsVisibility()` false, the flag hides nothing), so
   it shows or hides, with `IMapObject.setVisible`, the map items in the group **and its subgroups** that carry
   this plugin's owner tag, as they are when the EDT task runs:
   - **other plugins' and the user's items are never changed** (BHV-TX-11 lets a plugin restyle foreign items
     only where a contract says so; this one now says no, since hiding a shared group such as `Friendly` would
     otherwise hide everyone's markers);
   - **items added to the group later keep their own visibility**: there is no group state to inherit, and the
     bridge keeps no watcher;
   - the answer is `'true'` whenever a group matched, even if it holds none of the plugin's items (BHV-GE-37).
   Since `addMarker`'s `options.group` has no effect (#46), the plugin's items reach a user group only when the user
   adds them; in TAKX's own groups (`Markers/CoT 2525/Friendly`, ...) they are there by type. The Test page run's
   `map-group-visibility` check verifies this in TAKX: in `Friendly`, the plugin's marker is hidden and shown again
   while a marker TAKX made for no plugin stays visible (visibility read by `TakxTruth`).
6. **`destroy()`** removes the groups created through that panel that the plugin still owns, and drops their
   records (BHV-TX-10). Groups from another panel or an earlier TAKX run stay owned. **It restores no visibility**
   (review round 2), as atak-reactive's `dispose()` didn't: the hidden state lives on each `IMapObject`. Markers and
   non-archived shapes the panel created are removed anyway, but the plugin's items that outlive the panel stay
   hidden: archived shapes (#48) and items made through the plugin's other open panels. For example,
   `setGroupVisible('Shapes','false')` and then closing the panel leaves the archived shapes hidden. A page shows
   them again with `setGroupVisible(..., 'true')`, and the user can show them in TAKX's Explorer
   (`MapObjectExplorable.setVisible` delegates to the item). Whether a hidden archived shape is still hidden after
   a TAKX restart was **not checked**.
7. **`MapItemData.group` stays the item's CoT type** (`IMapObject.getGroupName()`, #46). It names no Explorer group,
   so `MapItemFilter.group` and `getMapGroups` name different things; recorded in the parity notes.

Where it is recorded: `spec/contract/mapgroups.yaml` (no `fallback:` any more), `spec/behavior/geometry.md`
BHV-GE-33..37, `spec/behavior/takx.md` BHV-TX-11, the four method fixtures (`createMapGroup` "under a parent" now
`'false'`; new cases for sort order, foreign same-name groups, a group deleted in TAKX, case-insensitive
`visible`, empty name), and `behaviour` notes for the four methods in `sdk/parity-allowlist.json`.

The spike that led to the choice follows unchanged.

## Spike

Throw-away code (a `spike-47` check set in the example plugin, not committed), run through
`scripts/takx-session.sh` three times (sessions `spike47-1..3`, 26-27 s each, all exit 0) on a fresh ProjectData,
plus `javap`/`javap -c` of `platform-5.8.0.jar` and its main `load/` jar.

### TAKX API used
- `IExplorerManagerDelegate` resolves through CDI; `getDefaultExplorerDelegate()` gives the one Explorer
  (`IExplorerDelegate` itself doesn't resolve through CDI).
- List: `IExplorerDelegate.getExplorables()`, `getParent(e)`, `getChildren(e)`, `getAncestors(e)`,
  `IExplorable.isGroup()`/`getDisplayName()`/`isVisible()`/`supportsVisibility()`.
- Create: `IExplorerDelegate.createManualGroup(name)` → `IManualExplorableGroup` (an `IUserExplorableGroup`).
  `getOrAddExplorableGroup(name, parentPath, icon)` **ignores `parentPath`** (bytecode: it calls
  `ExplorerController.getOrCreateManualGroup(name, icon, true)`, a find-by-display-name-or-create).
- Remove: `IExplorerDelegate.removeExplorable(group, false)`.
- Visibility: `IExplorable.setVisible(boolean)`; `IMapObject.setVisible(boolean)` for items.

### What TAKX has
| Question | Finding (in TAKX unless marked javap) |
|---|---|
| Tree | Root `Home`; its children (order varies between runs, a hash set): `Markers`, `Shapes`, `Groups`, `Apps`, `Annotations`, `Navigation`, `Team`, `Alerts`, `Media`, `Hashtags`, `File Overlays`. All `PathExplorableGroup`, built by TAKX from path providers. Markers sit at `Markers/CoT 2525/Friendly` (or `Hostile`), shapes under `Shapes`. |
| Item count | Each group's direct children split into groups and items, so "direct items" (BHV-GE-33) is computable: `Friendly` 3 items, `Hostile` 1, `CoT 2525` 0 items + 2 groups. |
| User groups | `createManualGroup("X")` makes a TAKX "Standard" user group with key `gov.takx.explorer.GROUP/Standard/<random UUID>`, always under `Home/Groups`, never at `Home`. TAKX's own "Edit group" dialog (javap) has only name, type (Standard/Rules-Based) and member map objects: **user groups are flat**. |
| Nesting | No API. `groupA.addChild(groupB)` succeeds but leaves the Explorer inconsistent: B's `getGroups()` is `[Groups, A]` while `IExplorerDelegate.getParent(B)` stays `Groups`; removing B from `Groups` with `removeChild` doesn't update B's groups. Not a supported tree edit. |
| Duplicate names | Allowed: a second `createManualGroup("Spike47-A")` makes a second group with the same name and a new key. |
| Members | A map object joins a user group by `group.addChild(mapObjectExplorable)` (it stays in `Markers/...` too: `groups=[Friendly, Spike47-A]`), which is what the dialog's member list does. |
| Group visibility | **None.** `supportsVisibility()` is `false` on every group, user and path alike. `setVisible(false)` on a user group only flips its flag: its member's `IMapObjectExplorable.isVisible()` and `IMapObject.isVisible()` stay `true`, read in the same EDT task and again 2 s later. Same on a path group (`Friendly`). `IMapObject.setVisible(false)` on the item itself does hide it (the explorable follows). |
| Remove | `removeExplorable(group, false)` removes it (`hasExplorable(key)` false afterwards). |
| Ownership | `getOwner()` is TAKX's `ExplorerController` for every group: no plugin owner, no metadata. BHV-TX-11 would need the owned keys kept by the plugin (its preference node). `isPersist()` is `true` by default, so a user group survives a TAKX restart (javap: `ManualExplorableGroupPersistor`). |
| `MapItemData.group` | **Unrelated.** `IMapObject.getGroupName()` is the CoT type (`a-f-G`, `a-h-G`, `b-m-p-s-m`, `u-d-c-c`), while the Explorer puts those markers in `Friendly`/`Hostile`. No Explorer group is named after a `MapItemData.group`, so `MapItemFilter.group` and `getMapGroups` would name different things. |
| `MapObjectGroupNames` | Constants (`DEVICES_GROUP`, `FILES_GROUP`, `MAP_TOOLS`, `NAVIGATION_GROUP`) for plugin definitions' group names, not an Explorer API. |

### Against the contract
| Method | Maps? |
|---|---|
| `getMapGroups` | Yes: `Home`'s children, recursive, `itemCount` = direct non-group children, sorted by name for a stable order. |
| `createMapGroup(name, '')` | Only as "a user group under `Groups`", not at the root `getMapGroups` returns. |
| `createMapGroup(name, parent)` | **No** for any parent except `Groups` itself (fixture "under a parent": `('Team A','Ops')` → `'true'` can't be honoured). |
| `removeMapGroup` | Yes, with ownership kept in the plugin's preference node (by group key). |
| `setGroupVisible` | **No** natively: TAKX groups have no visibility. Only an emulation: set `IMapObject.setVisible` on the group's current member items. Items added later aren't hidden, TAKX's Explorer shows no hidden group, and hiding a path group like `Friendly` would hide other plugins' and the user's markers. |

## Options considered
1. **Defer map groups** (the spike's recommendation; not chosen). As the contract's `fallback` and `25-sdk-port-scope.md` say:
   - SDK: `getMapGroups`, `createMapGroup`, `removeMapGroup`, `setGroupVisible`, `useMapGroups` and the type
     `MapGroupData` leave `sdk/src/index.ts`/`types/index.ts`; six `deferred` entries in `sdk/parity-allowlist.json`
     ("Map groups: TAKX 5.8 has no nested user groups or group visibility, #47"); `bridge/mapGroups.ts`,
     `mock/mapGroups.ts`, `__tests__/mapGroups.test.ts` and the group parts of `bridge.ts`, `core.test.ts`,
     `bridgeCall.test.ts`, `bridgeMissing26`, `resync26`, `setup.ts` and `spec.test.ts` go with them.
     `MapItemData.group` and `MapItemFilter.group` stay (they are the TAKX type name, #46).
   - Spec: `contract/mapgroups.yaml` and the four method fixtures plus `types/MapGroupData.json` are removed;
     BHV-GE-33..37 move to geometry.md's "Not in 0.1.0" table; BHV-GE-38/BHV-TX-10 and BHV-TX-11 drop "map groups";
     `spec/README.md`, `mapitems.yaml`'s cross-reference and `host.md`/`takx.md` mentions are updated.
   - Bridge: `MapGroupsBridge`/`MapGroupsDomain` are deleted (with their `Domains`/`TakxBridge` lines) or kept empty
     with an empty `PENDING`; `ContractTest` then sees no map group method in `bridge.ts`.
   - Test page: `get-map-groups`, `use-map-groups`, `map-group-create-remove` are removed with the reason, the
     group parts of `cleanup` and `hookProbe.tsx`, and `TakxTruth`'s `mapGroups` line; `StubFeatureBridge` loses
     its `StubGroup`. `HeadlessChecks`' required/stub lists are updated.
   - Cost: apps written for `@atak-reactive/sdk` that call map groups no longer compile against
     `@takx-reactive/sdk` 0.1.0. Reversible: a later release can add them back once TAKX has a model for them.
2. **Partial mapping with recorded differences (chosen by the owner).** Implement on the Explorer:
   `getMapGroups` = `Home`'s tree (sorted, direct item counts); `createMapGroup(name, '')` and
   `(name, 'Groups')` create a TAKX user group under `Groups`, any other parent → `'false'`;
   `removeMapGroup` removes this plugin's groups (keys in its preference node, re-checked in the EDT task);
   `setGroupVisible` hides/shows the group's current member items through `IMapObject.setVisible`, or is made to
   return `'false'` for every group. Fixture "under a parent" and BHV-GE-35's root rule change; `setGroupVisible`
   either emulates (with the side effects above) or never works. A `behaviour` entry per method in the allowlist.
   The spike didn't recommend it: three of the four methods differ from `@atak-reactive/sdk`, the parent
   argument mostly can't be used, and an emulated visibility that TAKX's own UI can't show or undo is a trap
   for app authors.
3. **Nesting through `addChild`.** Rejected: leaves TAKX's Explorer model inconsistent (see Nesting).
4. **Map groups as TAKX layers (`gov.takx.api.layer`).** Not pursued: layers are imagery/feature sources, not
   containers of map objects, so neither `itemCount` nor membership would mean anything.

## Consequences
- Apps written for `@atak-reactive/sdk` keep compiling; at run time, a nested `createMapGroup` returns `false`, and
  `setGroupVisible` affects only the plugin's own items. Both are in the parity notes and the spec.
- `25-sdk-port-scope.md`'s premise ("the Explorer's user groups ... the counterpart of ATAK's map group tree") is
  wrong for TAKX 5.8: user groups are flat member lists without visibility. This file records the corrected mapping.
- Code: `MapGroupsBridge`/`MapGroupsDomain`, plus `MapGroupsHost` (what the domain needs from TAKX, faked in JUnit)
  and `MapGroupsTakx` (TAKX's Explorer and preferences). `TakxTruth.mapGroups` reads the root names through
  `IExplorerManagerDelegate`, never the bridge. `HeadlessChecks` gains the two TAKX-restart checks.
- Reversible: if a later TAKX gains nested user groups or group visibility, the refusal and the item-level
  emulation can be replaced without changing a signature.

**Context:** #47 (Phase 3), hand-offs from #43/#54; `25-sdk-port-scope.md` (fallback), `26-core-mapitems-port.md`,
`32-test-page-port.md` 3a, `46-markers-and-map-items.md` (group = TAKX's type group), spec `contract/mapgroups.yaml`,
`behavior/geometry.md` BHV-GE-33..38, `behavior/takx.md` BHV-TX-10/11.

**Made by:** the owner (partial mapping over deferral); implementer agent, #47 (spike, the parent refusal, the
ownership record and the item-visibility rules).
