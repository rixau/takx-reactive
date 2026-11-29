# #43 merged after review round 3, remaining findings moved to #54

**Decision:** PR #53 (the TAKX spec, fixtures and defect triage) was merged into `release/0.1.0` after its third review round still had two findings. The findings moved to follow-up ticket #54, and #46 and #49 depend on it.

**Context:** #43 / PR #53. Round 3 found (1) a race in BHV-TX-11 where, after an internal `sendCot` with a new uid, the runtime stamped the owner tag later and could take over an item another plugin created first; (2) stale wording in `removeShape`, `removeMarker`, `addCircle`, `addEllipse`, `addRectangle`. All of Phase 3 was waiting on #43.

**Options considered:**
- A fourth review round. Rejected: the findings were small and well-defined, and every Phase 3 ticket was blocked meanwhile.
- Merge and follow up (chosen). The race is in the spec, not code; no implementation of it existed yet, and the tickets that implement it (#46, #49) were made to depend on the fix.

**Consequences:** the spec on `release/0.1.0` carried the known race until #54 merged. From here on, decisions after a third failed review round are made by the orchestrator, not the owner, and logged like this one (runbook #2).

**Made by:** owner (this instance); the policy change too.
