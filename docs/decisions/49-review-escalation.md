# #49 merged after review round 3, one docs finding fixed in a follow-up

**Decision:** PR #67 (CoT send and receive) was merged after its third review round. That round found no functional problem, only that `49-cot-send-receive.md` overstated a fix: TAKX's icon error is gone for a `__group` with a team and a role, but still happens for a team with no role. The wording was corrected in the same docs PR as this file.

**Context:** #49 / PR #67. Rounds 1–2 found and closed a cross-plugin race (TAKX's delayed internal-CoT import could move another plugin's item) and two import mismatches. Round 3 confirmed the fixes, that holding icon redraws behind TAKX's `importing` flag doesn't reopen the race, and that network safety is unchanged.

**Options considered:**
- A fourth round on a docs-only finding. Rejected: no code change needed.
- Invent a default role so TAKX never throws. Rejected: TAKX's own import throws the same way, and a made-up role would be wrong data.
- Merge and correct the wording (chosen).

**Consequences:** a page sending a team without a role gets correct data but TAKX logs an icon error, as it would for the same CoT from the network.

**Made by:** orchestrator (runbook #2: decisions after a third failed round are made by the orchestrator and logged).
