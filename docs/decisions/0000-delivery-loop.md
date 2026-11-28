# Delivery by an agent loop

**Decision:** 0.1.0 is delivered by the loop in #2: phases one at a time and advancing automatically; tickets per phase; up to 3 implementer agents in parallel; a functionality-only review on every PR; the loop merges into `release/0.1.0` after review and green CI; one TAKX shared through a `flock` lock; major decisions logged here and summarised at the end.

**Context:** Owner request, #2.

**Consequences:** the loop stops for publishing, merging to `main`, the Windows smoke test, scope cuts that change what 0.1.0 means, and blocked tickets.

**Made by:** owner.
