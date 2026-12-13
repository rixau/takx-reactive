# Licensed like atak-reactive: the Java side GPL-3.0-only, the SDK and CLI MIT, one `license.txt` line per component

**Decision (made by: owner, on #109):** follow atak-reactive's licensing.
- **GPLv3, SPDX `GPL-3.0-only`:** the Java side. That is `dev.atakreactive:takx-bridge`, `takx-runtime`, `takx-runtime-dev` and the example plugin. The text is the root `LICENSE`, byte for byte atak-reactive's (the FSF's GPLv3 text).
- **MIT:** `@takx-reactive/sdk` and `@takx-reactive/cli`. Each has its own `LICENSE`, as atak-reactive's `sdk/LICENSE` and `cli/LICENSE` do, with "Copyright (c) 2026 takx-reactive contributors".
- **Why GPLv3 for the Java side:** the project chose it to match atak-reactive. TAKX doesn't impose it; TAKX's own licence terms aren't known here. In atak-reactive the reason is different: the bridge links the ATAK SDK, which is GPLv3. The README says so.

**`-only`, not `-or-later`** (implementer, #141): atak-reactive ships the bare GPLv3 text, with no "or any later version" notice anywhere, and its README says "GPLv3". `GPL-3.0-only` says no more than that. Its Gradle POM metadata doesn't help: it still says "The Unlicense", which contradicts its LICENSE. That is atak-reactive's to fix; per the runbook it is noted here, not reported there. Switching to `-or-later` later is one line: `scripts/set-license.sh java GPL-3.0-or-later`.

## How it's wired (amends `100-license-source.md`)

`100-license-source.md` had one value for everything. It is now one line per component:

```
java=GPL-3.0-only
sdk=MIT
cli=MIT
```

`#` comments are allowed. Each value is still `PENDING` or exactly a key of `scripts/license-ids.json`. `node scripts/license-pack.mjs valid` is the rule: every component exactly once, nothing else.

**Licence texts:** `license-ids.json` now gives each id its POM URL and the phrases its text must contain. `license-pack.mjs text <id> <file>` checks a file against them: the first line, plus a phrase such as "Version 3, 29 June 2007" or "Permission is hereby granted, free of charge". It is a sanity check that the right text is in the right place, not a full comparison.

**What each line drives:**

| Line | Drives |
|---|---|
| `java=` | The three POMs' `<license>`: `GPL-3.0-only` and `https://www.gnu.org/licenses/gpl-3.0.txt`.<br>The root `LICENSE` as `META-INF/LICENSE` in every jar: bridge, runtime and dev runtime (main, sources, javadoc), and now the example plugin jar too. In the runtime jars it sits next to `META-INF/THIRD-PARTY-NOTICES`.<br>Gradle's remote-publish guard.<br>`publish-example.yml`'s release gate. |
| `sdk=`, `cli=` | That package's `"license"` (and its lockfile's), and its `"private"` while `PENDING`.<br>Its `LICENSE`: now a committed file in `sdk/` and `cli/`, no longer a gitignored copy of the root one. `prepack` checks it is the package's licence text, so npm packs the right one. |

**`"private": true` is gone** from both package.json files. `scripts/set-license.sh <component> <id>` (was `<id>`) still sets it for `PENDING` and removes it for a real id. All of #100's guards still work for any component switched back to `PENDING`: `scripts/test-check-license.sh` shows each one on a copy.

**Checks:**
- **`scripts/check-license.sh` (strict) passes on the checkout.** It now also checks:
  - each licence text against its id;
  - that an MIT `LICENSE` names "takx-reactive contributors", so the template's placeholder can't ship;
  - the POM `<url>`;
  - the example jar.

  CI's `license` job runs it strictly. It ran `--warn` until now.
- **`scripts/check-release.sh` checks each component's licence:**
  - `pack`: each package.json's `"license"` equals its line, and its `LICENSE` is that licence's text and is in the tarball;
  - `bridge-jar`, `runtime-jars` and `example-jar`: `META-INF/LICENSE` equals the root `LICENSE`;
  - `publishable`: no component is `PENDING`.
- **`publish-npm.sh`** compares each tarball with its own line.
- **`publish-example-release.sh`** reads `java=`.

**Example previews (`105-example-previews-on-github-releases.md`).** With `java=` real, the licence gate is met, so a PR's preview becomes a public pre-release (`example-preview-pr<N>`). One addition: a PR also needs a licensed **base** branch (`license.txt` at the PR's base has a real `java=`).
- Without it, the PR that sets the licence would publish a pre-release of itself before review.
- With it, this PR (#141) gets a workflow artifact only, and every same-repo PR after it gets a pre-release.
- A PR can't turn releases on for itself in general either.

**Out of scope:** licence headers in source files. atak-reactive has none.

## Compatibility (resolves `102-*`'s licence questions; to confirm, not legal advice)

| Component | Licence | Bundled into | Verdict and what it requires | Covered by |
|---|---|---|---|---|
| GeographicLib geodesic (Charles Karney), ported in `sdk/src/geo/geodesic.ts` | MIT | the MIT SDK's `dist/` | Fine: MIT in MIT. Requires keeping its notice in copies. | A `/*!` legal comment that the bundle keeps. `licenseNotice.test.ts` checks both bundles. |
| `@atak-reactive/sdk` and CLI code the SDK and CLI were ported from | MIT (same owner) | SDK, CLI | Fine. | — |
| Gradle Wrapper 8.14.3 (`gradlew`, `gradlew.bat`, `gradle-wrapper.jar`, `.properties`), copied into `dist/templates/wrapper/` for `init` | Apache-2.0 | the MIT CLI's npm package (not the CLI's own code) | Fine: shipped unmodified next to MIT code. Apache-2.0 §4 needs a copy of the licence and the files' notices kept. The scripts keep their Apache-2.0 headers; the jar has none. (Review round 1, PR #144.) | `cli/THIRD-PARTY-NOTICES`: attribution plus the full Apache-2.0 text, in the tarball through `files`. `check-release.sh pack` fails without it. |
| atak-reactive's bridge (if any Java was ported) | GPLv3 | the bridge | Fine: GPLv3 in GPLv3. | — |
| OpenJFX 21.0.5 (classes and its own natives) | GPLv2 + Classpath Exception | the runtime's `lib/` | Fine inside a GPLv3 runtime. The exception allows linking from code under any licence, and the jars stay separate, unmodified files in `lib/`. Shipping OpenJFX binaries still needs GPLv2's terms for them: the licence texts, and the corresponding source. | `THIRD-PARTY-NOTICES` §1. Texts in `META-INF/legal/openjfx/`. Source: github.com/openjdk/jfx21u, tag 21.0.5+1. |
| GStreamer 1.22.6, GLib 2.78.1 | LGPL 2.1 | `lib/` (natives) | Fine. Needs the licence and notice, and the corresponding source of those libraries. Users must be able to replace the libraries, which they can: separate, unmodified `.so`/`.dll` files. | §4, §5. `gstreamer.md`, `glib.md`. The same jfx21u source. |
| WebKit 619.1 | LGPL 2/2.1, BSD-style parts | `lib/` (natives) | The same as GStreamer. | §8. `webkit.md`. |
| ICU, libxml2, libxslt, libffi, Mesa headers, DirectShow samples, IJG JPEG | Unicode, MIT, IJG | inside OpenJFX's natives | Fine. Each needs its notice kept. | §2, §3, §6, §7, §9, §10, with each file. |
| MSVC runtime and UCRT DLLs (Windows overlay) | Microsoft "Distributable Code" (Visual Studio licence) | `lib/javafx-graphics-*-win-overlay.jar` | Acceptable, as for OpenJFX itself (more below). | §11 says what they are and that they aren't under the GPL, the LGPL or takx-reactive's licence. |

**The MSVC runtime and UCRT DLLs** are distributed unmodified, only as part of OpenJFX, as a program that adds significant functionality. Microsoft's terms forbid putting Distributable Code under a licence that requires its source to be disclosed (an "Excluded License").
- The DLLs aren't put under the GPL: they are separate files in an aggregate, as OpenJDK and OpenJFX ship them.
- GPLv3's System Libraries definition covers a compiler's runtime libraries, and GPLv3 (unlike v2) allows them to be shipped with the work.
- Microsoft ships no text and none is required. Dropping them and relying on the system's VC++ runtime stays possible but is untested (`102-*`).

**`THIRD-PARTY-NOTICES` covers it.** It names every bundled native library, its licence and its notice file, and gives the source location. `checkBuildStamps` fails the build if a native is unnamed or a legal file is missing.
- Its last sentence used to say it doesn't state takx-reactive's own licence. It now points at `META-INF/LICENSE` (GPL-3.0-only) and says the bundled libraries keep their own licences.

**Open points for the owner** (not blocking 0.1.0; nothing here changes the licences chosen):
1. **Source for OpenJFX, GStreamer and WebKit.** GPLv2 §3 and LGPL 2.1 §6 ask the distributor to ship the source, or a written offer, with the binaries. A pointer to the upstream jfx21u tag, which is what the notices give, is common practice but weaker than either: it depends on upstream staying up.
   - The safe option: keep a copy of jfx21u at `21.0.5+1`, for example a source archive attached to each release or a fork under `rixau`, and name it in the notices.
   - The same applies to the runtime jar on the example pre-releases, which go public once this merges.
2. **TAKX's licence.** The GPLv3 bridge and runtime are compiled against TAKX's own API jars (compile-only, never bundled) and run inside TAKX. TAKX's terms are unknown here.
   - If TAKX isn't GPL-compatible, a GPLv3 plugin that only works inside it is the "GPL plugin in a non-free host" case of the FSF FAQ.
   - Our own code is fine, since the copyright holders chose this licence. The risk is for downstream plugin authors, who must ship their plugin, bridge included, under GPLv3.
   - The usual remedy is a GPLv3 §7 additional permission to link with TAKX, as OpenJFX's Classpath Exception does for Java. atak-reactive doesn't need one, because ATAK's SDK is GPLv3. Whether takx-reactive should add one is the owner's call; it is a one-paragraph addition, but it would differ from atak-reactive.
3. **Plugins made with `takx-reactive init`** merge the GPLv3 bridge into their jar, so a distributed plugin is a GPLv3 work. The README says so. The scaffold adds no `LICENSE` of its own; picking the plugin's licence is the author's job.

## Context

- #109: the owner's answer.
- #141: this change.
- `100-license-source.md`: the single value and the publish gates, amended here.
- `101-release-check.md`, `104-publish-workflow.md`.
- `105-example-previews-on-github-releases.md`: previews turn on.
- `102-one-runtime-jar-for-linux-and-windows.md`: its redistribution questions are answered above.
- atak-reactive `origin/main`: `LICENSE`, `sdk/LICENSE`, `cli/LICENSE`, and its README's License section.

## Options considered

- **One licence for everything** (GPLv3, or MIT). Rejected by the owner, who wanted atak-reactive's split. MIT for the SDK and CLI also keeps the web half of a plugin free of copyleft.
- **`GPL-3.0-or-later`.** Not chosen: see "`-only`" above.
- **A JSON or per-package licence file instead of `license.txt` lines.** Not chosen: shell, Groovy and Node all read `component=ID` with one `sed` or regex, and `license.txt` stays the one place, as #100 intended.
- **Keep copying the root `LICENSE` into `sdk/` and `cli/` at `prepack`.** Rejected: the root text is now GPLv3, and the packages are MIT.
- **Let the PR that sets the licence create its own preview pre-release.** Rejected: it would release before review, and the coordinator asked for no release from this PR.

## Consequences

- Nothing in the repository blocks publishing on licence grounds any more. A real `publish.yml` run still needs the owner's dispatch, approvals and secrets (#110, #115).
- **After this merges, every same-repo PR touching the example, bridge, runtime or SDK creates a public pre-release.**
- Changing a licence later is `scripts/set-license.sh <component> <id>` plus that component's text. `scripts/check-license.sh` says what else disagrees.

**Made by:** owner (the licences, #109). Implementer agent, #141 (`-only`, the wiring, the base-branch rule for previews, and the compatibility notes).
