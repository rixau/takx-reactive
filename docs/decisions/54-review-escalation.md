# #54 merged after review round 3, CoT re-send finding moved to #49

**Decision:** PR #56 (the BHV-TX-11 owner-stamp fixes) was merged after its third review round still had one finding. The finding moved into #49's scope rather than a new ticket.

**Context:** #54 / PR #56. Round 3 confirmed no cross-plugin takeover path remains, and accepted the recorded shapes residual (a check-then-create window reachable only by raw-API plugins, TAKX itself or the network). Its one finding: TAKX's `getOrCreateMapObject` returns an existing object without applying the CoT event, and its key ignores the uid, so the spec's "re-send your own uid to move/expire a track" doesn't hold and re-sends could duplicate tracks.

**Options considered:**
- A fourth round on the spec. Rejected: the finding is CoT-only, depends on TAKX behaviour only #49 can confirm in a running TAKX, and #44 onward were waiting.
- New follow-up ticket. Rejected: #49 implements exactly this code path and already depends on #54.
- Fold into #49 (chosen): key the map object by uid, apply owned re-sends through a named update call, add a TAKX check, correct the spec clauses; or record the residual if TAKX has no update call.

**Consequences:** the merged spec's CoT re-send clause is knowingly incomplete until #49 lands. Security is unaffected.

**Made by:** orchestrator (per runbook #2: decisions after a third failed round are made by the orchestrator and logged).
