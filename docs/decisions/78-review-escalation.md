# 78: Merge the session hand-over after review round 3, with a follow-up

**Decision:** Merge PR #85 (#78) after review round 3 with one finding open, and track it in #92.

**Context:** PR #85, ticket #78. Round 3 confirmed the round-1 and round-2 fixes (138 selftest checks ok, 0 FAIL; install and owner's TAKX restored every time). It found one problem: a session that runs after a blocked hand-over reports the block twice (two quarantine folders, duplicate `installDiffers` entries).

**Options considered:**
- Merge and follow up (chosen). The finding only affects reporting. It never touches the install or the owner's TAKX, and #74, #76 and #77 are waiting on hand-over mode.
- Allow a fourth round. That would hold up three tickets over a reporting duplicate.

**Consequences:** Until #92 lands, a session after a blocked hand-over leaves an extra quarantine folder and shows each path twice in `installDiffers`.

**Made by:** orchestrator (review-round limit, per runbook #2).
