# Decision log

One file per major decision, named `<ticket number>-<slug>.md`. Entries made before the loop started use `0000-`.

**Log it** when a decision changes a public API or SDK signature, adds an intentional difference from `@atak-reactive/sdk`, picks a dependency or version, changes architecture (threading, runtime/bridge split, security model, user-visible layout), cuts, defers or adds roadmap scope, changes CI, release or versioning, or deviates from the roadmap (#1), its review, or the spike.

**Don't log** names, internal file layout, test structure or similar small choices.

Each entry has: Decision, Context, Options considered, Consequences, Made by. The PR that makes a decision adds its file.
