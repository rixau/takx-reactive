# SDK API parity check: declaration-syntax comparison, member-level allowlist, reference pinned as an npm devDependency

**Decision:**

**1. What is compared.** `sdk/scripts/parity.ts` (`npm run parity`, after `npm run build`) loads the built `sdk/dist/index.d.ts` and the reference's `dist/index.d.ts` with the TypeScript compiler API and lists every export (`checker.getExportsOfModule`, aliases resolved, so `hasBridgeMethod as isSupported` is `isSupported`). Each export becomes a canonical text: its **kind** (`function`, `const`, `class`, `interface`, `type`, or a combination) and its **signature**:
- Functions: every overload, in order: type parameters, parameter types with optional and rest markers, return type.
- Interfaces, object-literal type aliases and exported classes: **member by member**, inherited members included (`SelfLocation extends GeoPoint` matches the same fields written out), with optional and `readonly` markers. Classes also compare their constructor and `extends`; private and protected members are ignored.
- A `const` whose type is a non-exported class (`mapItemStore: MapItemStore`, `cotStore`): its public instance members, so a store method change is caught although the class isn't exported.
- Other consts and type aliases: their type text.

A difference is `missing` (in atak-reactive, not here), `extra` (here only) or `changed`, keyed by the export name, or `Export.member` for a member (`AtakEventMap.intentReceived`, `mapItemStore.subscribe`). A kind change (an object `type` turned `interface`, a `function` turned `const`) is a `changed`, as the ticket asks.

**2. Normalisation: what doesn't count as a difference.** Texts are built from the declarations' **type syntax**, not from the checker's printed types:
- Formatting, comments and JSDoc.
- Parameter names (`p0`, `p1`, ...). Type parameter names do count.
- Order of union and intersection members (sorted, nested unions flattened) and of object-literal members.
- String literal quoting, redundant parentheses.
- **Helper type aliases local to the file and not exported are inlined**, generic ones with their arguments substituted. atak-reactive's `Listener<AtakEventMap[E]>` and a written-out `(data: AtakEventMap[E]) => void` are the same. Library aliases (`Record`, `ReadonlySet`) and exported types stay as names.
- Exported types referenced by name are compared once, in their own entry, so a change to `GeoPoint` is one difference, not one per function that uses it.

What isn't compared: the `declare global` augmentation (`window._atak` vs `window._takx`, an internal transport, `25-sdk-port-scope.md`), and the non-exported `NativeBridge`.

**3. Allowlist: `sdk/parity-allowlist.json`.** `{ "entries": [ { "export", "category", "reason", "decision", "atak"?, "takx"? } ] }`:
- `export` is a difference key: an export name or `Export.member`.
- `category` says which difference it explains:
  - `android-only` and `deferred` explain a `missing`;
  - `takx-only` explains an `extra`;
  - `signature` explains a `changed`, and must carry **both** sides' canonical texts as the check prints them: `atak` (the reference) and `takx` (this SDK). Both must match exactly. If either side drifts (ours in a PR, or atak-reactive's at a version bump), the entry stops matching: the difference is unexplained and the entry stale. `signature` is the only category that records a signature; `android-only`, `deferred` and `takx-only` explain a one-sided presence, and `behaviour` isn't matched. (Review round 1 on PR #39: the first version stored only `takx`, so a reference bump could change `on` upstream unnoticed.)
  - `behaviour` entries are documentation only, never matched. They must still name exactly an export or `Export.member` this SDK has (no stray dots or whitespace, #79), and their decision file must exist.
- `decision` must be an existing `docs/decisions/*.md`. `reason` is required.
- At most one checked entry per key.
- At most one entry per `(export, category)`, `behaviour` included (#79): a second note on the same export is merged into the first, keeping both reasons, with `decision` the newer file and the older one cited in `reason`.

**4. The check fails on:**
- any difference without a matching entry;
- any non-`behaviour` entry that matches no difference (**stale**: the difference is gone, it has another type, or a `signature` entry's `takx` no longer matches);
- any malformed entry, including a repeated `(export, category)` (named as `duplicate entry: <export> (<category>)`).

The output names each one, prints both sides' texts, says how to fix it (port it, or allowlist it with a category and a decision file; for a signature the exact `atak` and `takx` strings to paste), and exits 1. `--list` prints every difference, explained or not.

**5. Allowlist granularity: members, not whole types.** `AtakEventMap`'s ten dropped events are ten entries (`AtakEventMap.intentReceived` `android-only`, `AtakEventMap.chatMessage` `deferred`, ...), not one `signature` entry for the whole type as `25-event-map-and-on-off.md` planned. Each gets its true category, and a new or retyped member still fails.

**6. Pinning: `@atak-reactive/sdk` as an exact devDependency.** `"@atak-reactive/sdk": "0.5.1"` in `sdk/package.json`; `npm ci` installs the tarball checked against the `sha512` integrity in `sdk/package-lock.json`. The script refuses to run unless `package.json` pins an exact version and the installed one matches. It reads only `dist/index.d.ts`; nothing imports the package's code. Bump policy: a deliberate PR runs `npm install --save-dev --save-exact @atak-reactive/sdk@<version>`, runs the check, and ports or allowlists each new difference with a decision file. That PR is a CI change and logs a decision. Dependabot-style automatic bumps are not wanted, because every bump needs those decisions.

**7. CI.** A step `SDK API parity with @atak-reactive/sdk` in the existing `sdk-tests` job, after the build. It needs no secrets, so it runs on fork PRs. The job's single step is split into install+build, typecheck, test and parity; the last three run whenever the build succeeded, so a type error or failing test doesn't hide the API report (and vice versa). The check's own rules have unit tests in `sdk/scripts/parity.test.ts`, run by `npm test`.

**8. Seeded allowlist (107 entries):**
- `android-only` 14: intents (6) plus `AtakEventMap.intentReceived`, back button (1 + `backPressed`), nav buttons (3 + `navVisible`), `AtakEventMap.dropDownClose` (`25-sdk-port-scope.md`).
- `deferred` 50: routes and navigation, geofences, chat, contacts, radial menu, drop-down sizing (44 exports), plus their 6 `AtakEventMap` members (`25-sdk-port-scope.md`).
- `takx-only` 15: `getVersionInfo`, `VersionInfo` (`9-…`); `BridgeUnavailableError`, `BridgeNotReadyError`, `BridgeMethodMissingError`, `isSupported` (`25-missing-bridge-methods.md`); 9 host event bus exports (`30-…`).
- `signature` 2: `on`, `off` (custom-name overload, `25-event-map-and-on-off.md`).
- `behaviour` 26: `SDK_VERSION`'s `unknown` (`9-…`); no mock inside TAKX (`isNative`, `25-missing-…`); the stores' and hooks' re-sync, `usePreference`'s setter and `removeMarker` (`26-…`); `stale`, `removeShape`, `cotStore`, `useCotEvent` (`27-…`); the coordinate strings, `''`/`null`, strict parsing, wrap and Karney distance (`28-…`); `useDropdownVisible` seeding and `closeDropdown` no-op (`29-…`); `on`/`off` for dropped events.

64 missing + 15 extra + 2 changed = 81 differences, all explained. That matches `25-sdk-port-scope.md`'s 136 = 82 ported + 54 not ported, with 82 + 15 = 97 exports here. #26–#30 recorded no other signature differences, and the check confirms it. No `…Async` variants exist yet (`0000-write-contract-sync.md`); they will be `takx-only` entries when added.

**Also in #31:** `toMGRS`, `toUTM`, `fromMGRS`, `fromUTM`, `formatCoordinate` and `distanceTo` are removed from `NativeBridge` (`CoordsBridge`), the mock and the tests' `createMockBridge` (`28-coordinates-in-typescript.md` item 6). Phase 3 implements only `getCoordinateFormat`.

**Context:** #31; `0000-sdk-lives-in-takx-reactive.md` (the drift guard); the Phase 2 decision files listed above.

**Options considered:**
- *Names only* (atak-reactive's `extract_inventory.py`). Rejected by the ticket: a signature change would pass.
- *Compare the checker's printed types* (`typeToString`). Rejected: union order follows internal type ids, which differ between programs, and aliases print inconsistently. Syntax plus normalisation is deterministic.
- *Structural comparison* (mutual assignability in one program). Rejected: a change to one type cascades into every function that uses it, so one decision would need dozens of entries, and generic overloads like `on` don't compare cleanly.
- *Whole-export allowlist entries only.* Rejected: an allowlisted `AtakEventMap` or `on` could drift further unnoticed. Member keys and the stored `atak`/`takx` texts keep entries exact.
- *Vendored `index.d.ts` with a hash check.* Rejected: it duplicates what npm's lockfile integrity already does, and a bump would mean copying a file by hand. The devDependency is also what the ticket asks for.
- *`npm pack` in CI.* Rejected: it needs network access to a moving tag unless pinned, and then it is the devDependency with extra steps.
- *A separate CI job.* Rejected: it would reinstall and rebuild the SDK that `sdk-tests` already built.
- *Run the script with `tsx`.* Rejected: a new dependency. Node 22 (`.nvmrc`) strips types (`--experimental-strip-types`), and `tsc` typechecks the scripts with the SDK.

**Consequences:**
- Any public API change to `@takx-reactive/sdk` (an added export, a changed parameter, a new store method) fails CI until it matches atak-reactive or is allowlisted with a decision file. Porting a deferred feature later means deleting its entries, or the stale check fails.
- Behaviour differences are not enforced, only recorded. The Test page (#32) and unit tests cover behaviour.
- Bumping the reference is a deliberate PR.
- Reversible; the script and allowlist are dev-only (not in the published package).

**Made by:** implementer agent, #31.
