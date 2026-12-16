# #150 (isolated TAKX sessions, panel test hook) is worked now, outside the 0.2.0 loop

**Decision:** #150 comes out of Phase 4 of the 0.2.0 roadmap (#159) and is worked now by a dedicated agent, before the loop starts. Its PRs still target `release/0.2.0`, get a functional review (at most 2 rounds) and merge on a clean review with CI green. The isolated session mode lands first, as its own PR, because it is what the rest depends on.

**Context:** #150, #157, roadmap #159, runbook #160. Every agent that runs TAKX takes the one global lock in `scripts/takx-session.sh`, which stops and restarts the owner's TAKX, so TAKX checks run one at a time across all sessions. With 3 implementers plus reviewers and verifiers, that lock would be the loop's bottleneck.

**Options considered:**
- Keep #150 in Phase 4 (the original plan). Rejected: Phases 1–3 would all queue on the single lock.
- Pull it forward as Phase 1 of the loop. Rejected by the owner in favour of starting it now, without waiting for the loop.

**Consequences:**
- Once `--isolated` merges, the runbook's TAKX lock section switches agents to isolated sessions, so several TAKX checks run at once and the owner's TAKX is no longer stopped. The lock becomes a bounded pool of slots rather than one lock.
- Phase 4 of #159 keeps #152 only.

**Made by:** owner, 2026-12-16.
