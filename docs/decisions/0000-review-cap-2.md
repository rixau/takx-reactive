# Cap reviews at 2 rounds

**Decision:** Each PR gets at most 2 review rounds. After round 2 the PR merges once CI is green: fixes for round-2 findings merge without a third review, or the remaining findings become a follow-up ticket. Only a **major** round-2 finding gets one more round: one that leaves `release/0.1.0` broken or insecure, or could damage the owner's TAKX install or data.

**Context:** Runbook #2, changed 2026-11-30. It replaces the earlier 3-round limit. Before this, PRs #84, #85 and #87 went to a third round.

**Options considered:**
- Keep 3 rounds. Each round costs a full review, often with a TAKX session through the lock.
- 2 rounds with a major-finding exception (chosen).

**Consequences:** Faster merges. Round-2 fixes merge without independent review unless a finding is major, so a regression introduced by such a fix is caught by the phase verifier rather than by a reviewer.

**Made by:** owner.
