# #72 merged after review round 3, guard coverage gap moved to #88

**Decision:** PR #87 (`takx-reactive init`) was merged after its third review round still had one finding. The finding became follow-up ticket #88.

**Context:** #72 / PR #87. Rounds 1–2 fixed reserved plugin ids and made the "no TAKX code in the plugin jar" guard read the TAKX install's own jars. Round 3 confirmed that works wherever TAKX is installed, but found that CI and author machines with only the three downloaded compile jars let TAKX's other jars (its main `load/` jars, the kernel module's third-party jars, natives) through silently, and that the CI step for it is skipped yet reports `ok`.

**Options considered:**
- A fourth round. Rejected: the fix (a committed TAKX jar manifest, fail-loud when neither install nor manifest is available) is a self-contained piece of work, and #73–#75 were waiting on `init`.
- Merge and follow up (chosen): #88 is in Phase 4 and depends on #73, which edits the same template.

**Consequences:** until #88 lands, the guard protects builds on machines with TAKX installed (every author testing in TAKX has it), but not CI or download-only machines.

**Made by:** orchestrator (runbook #2).
