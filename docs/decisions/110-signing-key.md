# takx-reactive signs with its own key, separate from atak-reactive's

**Decision:** the Maven Central artifacts are signed with a key made for takx-reactive, not with atak-reactive's
`300348D2F9D176C0`:
- `takx-reactive <ci@atakreactive.dev>`, key id `7EC852574A5DA8D5`;
- fingerprint `E9D6293BFC85B91C5A79A4737EC852574A5DA8D5`.

Its private key and passphrase are the `GPG_SIGNING_KEY` and `GPG_PASSPHRASE` secrets in the `release` environment.
`docs/releasing.md` names it, and a dry run with `release-key: true` must print `signing with key 7EC852574A5DA8D5`.

**Context:** #110 (owner secrets), `104-publish-workflow.md` (signing outside Gradle, `scripts/publish-maven.sh
sign`). The owner made the key and added the secrets; the coordinator passed the key on during #141 (PR for the
licences), which updated the docs.

**Options considered:**
- **Keep atak-reactive's key.** Rejected by the owner: one compromised key would then affect both projects, and
  revoking it would break both.

**Consequences:**
- Nothing in the workflow or scripts pins a key: `publish-maven.sh sign` signs with whichever single secret key
  `GPG_SIGNING_KEY` holds and prints its id and fingerprint. The check is the owner's, by reading that line, so
  only the docs changed.
- **To confirm before the first real publish** (seen on 2026-12-13 while making this change):
  - keys.openpgp.org serves `E9D6293B…7EC852574A5DA8D5`, but with no user id, because the address isn't verified
    there. Central looks keys up by fingerprint, which works without one.
  - keyserver.ubuntu.com has no key with this fingerprint. It does have a different `takx-reactive
    <ci@atakreactive.dev>` key, fingerprint `D3F3EE29B6F98D823266D76CDBFCE6FBBFE67405`, next to atak-reactive's.
  - So: check that `GPG_SIGNING_KEY` holds `7EC852574A5DA8D5` (the `release-key: true` dry run prints it). Then
    send it to keyserver.ubuntu.com (`gpg --keyserver keyserver.ubuntu.com --send-keys 7EC852574A5DA8D5`), and
    revoke or ignore the other key, whichever is unused.
- The decision files written before this (`104-publish-workflow.md`) keep the old id as history, with a pointer here.

**Made by:** owner.
