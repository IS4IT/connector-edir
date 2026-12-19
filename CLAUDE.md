# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A ConnId/Polygon connector for Novell/OpenText eDirectory, built as a ConnId bundle jar and
deployed into midPoint or a ConnID Java Connector Server. A common use case is migrating from
NetIQ/OpenText Identity Manager to midPoint, so trees usually carry DirXML schema and custom
object classes derived from the standard ones.

It is a **stripped fork of `Evolveum/connector-ldap`**. The generic LDAP connector, the AD
connector and three of the four sync strategies were deleted. What remains is the shared
`AbstractLdap*` base plus the `edirectory` package.

## The fork relationship — read this before editing anything under `src/main/java`

The shared base classes are kept in-tree, in their original
`com.evolveum.polygon.connector.ldap` package, **specifically so upstream commits stay
cherry-pickable** (README intro). Do not repackage, rename or "tidy" them; that is the one
thing the layout exists to protect.

Before changing a file, know which kind it is. Roughly 18 files under `src/main/java` are
byte-identical to upstream, 10 differ, and 5 (all of `edirectory/`) exist only here. Eight of
the 10 differ only by this fork's logging and renames. The other two carry real behaviour
changes: `AbstractLdapConfiguration` (`required=true` on five more properties, the narrowed
`synchronizationStrategy.allowedValues`, `Integer` port, `globalTimeout`) and `LdapConstants`
(`COMMON_ASSOCIATION_PAIRS` deleted). When cherry-picking into either, do not resolve conflicts
by taking upstream's side — that restores the deleted sync strategies to midPoint's dropdown.

```bash
git diff --quiet refs/remotes/upstream/master HEAD -- <file> && echo IDENTICAL || echo DIFFERS
git cat-file -e refs/remotes/upstream/master:<file> || echo FORK-ONLY
```

A bug in an identical or near-identical file is usually an **upstream** bug and belongs in a PR
to Evolveum rather than a local patch. `docs/review/98-upstream.md` classifies the known
ones and groups them into suggested PRs. Note the remote is called `upstream`, and there is also a
local branch literally named `upstream/master`, so refs are ambiguous — always use
`refs/remotes/upstream/master`.

### Repositories and remotes

- `origin` — `IS4IT/connector-edir`, this connector. A standalone repository, **not** a GitHub fork,
  default branch `main`. Its tags are this connector's own releases (`v3.0.0`, …) and nothing else.
- `upstream` — `Evolveum/connector-ldap`, fetched with `tagOpt --no-tags`. Upstream's tags
  (`v3.9.4`, …) must never reach this clone or `origin`: a pushed `v*` tag starts a release, and
  a local one is picked up by the version stamping below (a build then claims to be
  `3.9.2-101-g…`). Do not `git fetch --tags` from `upstream` or `fork`, or `git push --tags`.
- `fork` — `IS4IT/connector-ldap`, the GitHub fork of upstream, also `tagOpt --no-tags`: it
  carries upstream's tags. Pull requests to Evolveum are opened from it; it holds the `pr/*`
  branches and nothing of this connector.

Cherry-picks go either way within this one clone: an upstream commit onto `main`, or a fix from
`main` onto a `pr/*` branch.

Fork-local divergences worth knowing: `timeout` was renamed to `globalTimeout`, `port` is
`Integer` rather than `int` (so it can be missing; `validate()` refuses that), and `DiscoverConfigurationOp` was dropped from the implements
clause while its methods remain behind commented-out `//@Override` (so wizard discovery and the
partial connection test silently do nothing).

### Upstream PR branches

A fix to upstream code is made here first, then prepared for Evolveum as a local branch
`pr/<topic>` on `refs/remotes/upstream/master`, built in a scratch worktree: the same change, a test
adapted to upstream (`LdapConfiguration`, `LdapConnector`, embedded OpenDJ in `TestOpenDj` instead of
the rig), a `CHANGELOG.MD` entry (uppercase extension) under `[Unreleased]`, and a full upstream
`mvn test`. New test files there carry `/* SPDX-License-Identifier: Apache-2.0 */`, not an Evolveum
copyright. A branch is pushed to `fork` only when its PR is opened; which exist is listed in
`docs/review/99-summary.md`. They
are independent of each other, so some conflict when merged in sequence. The OpenDJ suite binds port
10389, so two upstream suites cannot run at the same time.

### Syncing with upstream

Upstream was last reviewed for this connector at `8f7b69a` (2026-11-25). Everything up to there
that touches code this fork kept is in, except changes that need a newer ConnId framework:

- **Do not bump `connector-parent` past `1.5.3.0-M3`.** `1.5.3.0` moves the ConnId framework
  from `1.6.0.0-RC1` to `1.7.0.0-M0`, and midPoint 4.10.x ships `1.6.0.0`: it refuses the bundle
  at startup ("requests an unrecognized framework version 1.7.0.0-M0 but available is 1.6.0.0")
  and the connector disappears from midPoint. Check `ConnectorBundle-FrameworkVersion` in the
  jar's manifest against the target midPoint before any parent bump.
- **Supported: midPoint 4.8.9 and later, Java 17, 21 and 25.** midPoint ships ConnId 1.6.0.0 from
  4.8.9 (4.8.0–4.8.8 have 1.5.x) through 4.10; 4.11 ships 1.7.0.0-M0 and loads this 1.6 bundle.
  A framework 1.7 bundle would therefore drop 4.8 LTS as well as 4.10. Checked on the rig with
  `MP_VER=4.8.16` and `MP_VER=4.11.1` (whose image runs Java 25): all of `TestMidPointIntegration`
  passes. A midPoint repository cannot be downgraded, so switching the
  rig's midPoint version means removing the `mp_data`, `mp_home` and `mp_connectors` volumes
  (eDirectory's stay).
- So upstream `81c10f8` (object class descriptions) is left out: `ObjectClassInfoBuilder
  .setDescription` only exists from framework 1.7.

When picking up later upstream commits, start the review from `8f7b69a`.

## Build and test

```bash
mvn clean package                 # produces target/connector-edir-<version>.jar
mvn test                          # live suites skip themselves when unconfigured
mvn test -Dtest=TestEDirectory    # one class
mvn test -Dtest=TestEDirectory#test145EnableFilterAgreesWithRead   # one method
```

Java 17. TestNG, not JUnit — surefire needs the explicit `surefire-testng` provider declared in
`pom.xml`, or every test is skipped silently. **No static analysis runs in the build** (no
spotbugs, pmd, checkstyle, errorprone) and none is inherited from `connector-parent`; CodeQL runs on
GitHub only (see "CI and releases").

When shelling out, note that `mvn ... | tail` masks the exit status; use `set -o pipefail` before
concluding a build passed.

### CI and releases

`.github/workflows/`, adapted from midpoint-diff:

- `ci.yml` (push and PR to `main`): `mvn verify` on JDK 17, 21 and 25, which runs only the tests that
  need no server; `.github/scripts/check-manifest.sh`, which fails unless the bundle declares
  framework 1.6.x and is named `com.evolveum.polygon.connector-edir`; the licence allowlist
  (`.github/sbom-licences.txt`) and Trivy (HIGH/CRITICAL, exceptions in `.trivyignore` with an
  expiry date) on the SBOM from `mvn -Psbom package`; gitleaks over the whole history.
- `codeql.yml` (Java and the workflows, weekly too) and `dependency-graph.yml` (for Dependabot).
- `release.yml`, on a `vX.Y.Z` or `vX.Y.Z-*` tag: runs CI on the tagged commit, `versions:set` to
  the tag, checks the manifest version, and publishes a GitHub Release with the jar, its `.sha256`
  and the SBOM, plus provenance and SBOM attestations. Notes come from the version's
  `CHANGELOG.md` section. The pom stays on `-SNAPSHOT`. To release: rename `[Unreleased]` in
  `CHANGELOG.md` to the version, commit "Release X.Y.Z", `git tag -a vX.Y.Z -m "connector-edir
  X.Y.Z"`, `git push origin vX.Y.Z`.

Dependabot (`.github/dependabot.yml`) ignores `connector-parent`, for the framework reason above.
gitleaks findings that are not secrets (the rig's throwaway passwords) are listed by fingerprint
in `.gitleaksignore`; a changed password line is reported again. The rig's eDirectory image cannot
run on hosted runners, so the live suites never run in CI.

`ConnectorBundle-Version`, and so midPoint's `connectorVersion`, comes from `git describe --tags
--dirty --match=v[0-9]*` (antrun `stamp-version-from-git` in `pom.xml`, overriding connector-parent's
`${bundle.version}`): `3.0.0` on the tag, `3.0.0-4-gabc1234` after it, `-dirty` with uncommitted
changes, the pom's `1.0.0-SNAPSHOT` when git has no tag to name. The jar's *file name* keeps the pom
version. Every distinct version is a new `ConnectorType` in midPoint, and resources need their
`connectorRef` moved to it.

### Tests that need no server

Failure paths are mostly tested without a directory:

- `search/TestSearchCompleteness` drives each search strategy against a scripted
  `LdapNetworkConnection` returning canned pages. Its `isRequestCompleted` must return false for
  closing a cursor early to send an ABANDON, which is what the abandon tests count.
- `connection/FakeLdapServer` is a socket-level LDAP server on localhost that answers binds with
  scripted result codes and every search with an empty root DSE, and records when the client
  closes each connection.
- `EntryCursorImpl.close()` closes the underlying `SearchCursor` but never reports itself closed;
  to check that a cursor was closed, capture the `SearchCursor` from `search(SearchRequest)`.

### Test configuration

Live tests read `src/test/resources/test.properties` **off the classpath**, not from `-D`
flags — that is what makes them behave identically in an IDE and on the command line. Copy
`test.properties.example`; its defaults describe the docker rig and work unedited. A system
property still overrides the file for a one-off (`-Dtest.edir.port=1636`).

Both suites skip when the file is absent **or** the server is unreachable, and fail when a
reachable server rejects the credentials. Deleting `test.properties` does not take effect until
`mvn clean` — `target/test-classes/` keeps the old copy.

The suites can be pointed at an existing eDirectory or midPoint, not just the rig, which is why
`EDirTestSupport.purgePreviousRuns` is scoped tightly: only the configured containers and object
classes, only names matching the generated `test-<purpose>-<epoch millis>` shape, with each DN
re-checked against its container before deletion. `TestEDirTestSupport` covers that matcher and
needs no server. Be careful loosening it.

Test objects are **left behind on purpose** for inspection; the next run purges the previous
run's.

## Test rig

```bash
docker/rig init      # up, wait for the tree, seed o=data  (~10 min on first build)
docker/rig deploy    # mvn clean package, stage the jar into midPoint, restart it
docker/rig seed | status | stop | down | wipe
```

Anything else is passed through to `docker compose`. See `docker/README.md` for the full
picture; the parts that bite:

- **`docker compose up` alone is not enough.** The vendor image restarts the Identity Vault part
  way through configuration and intermittently wedges on a "Could not find prompt ID" race that
  only a log truncation and restart clears. `docker/rig` handles both.
- **eDirectory is configured entirely through compose `environment:`**, not a mounted
  `silent.properties` — `/startidm.sh` replaces that file with a dump of the container
  environment whenever `INSTALL_ENGINE` is set, and only environment entries interpolate from
  `.env`, which is what makes the ports configurable.
- **No bind mounts anywhere.** The Docker context is colima, whose VM does not see every host
  path, and a bind mount of an unshared path silently appears as an empty directory instead of
  failing. Seed data is inlined in the compose file; jars are staged with `docker compose cp`.
- **The tree survives `down`** — it lives in the `edir_config` volume, because the container
  scripts keep eDirectory's data under `/config/idm/eDirectory_data` and expose it at the legacy
  path (same inode). Only `wipe` discards it. Do **not** add a volume for
  `/var/opt/novell/eDirectory`; it breaks `ndsconfig`.
- **Do not interrupt the first `init`.** eDirectory decides it is configured by the presence of
  `/config/idm/version.properties`, written only at the end; a container stopped before that
  cannot be restarted and must be wiped.
- Plaintext LDAP is refused by design (the image ends setup with "Require TLS for Simple Binds"),
  so tests use `connectionSecurity=ssl` with `allowUntrustedSsl=true` set **explicitly** — that
  is not the connector's default.

The eDirectory image is licensed and lives in a private registry (`docker login hub.is4it.de`),
linux/amd64 only, so the rig cannot run in public CI.

## Architecture

Template method throughout: `AbstractLdapConnector` / `AbstractSchemaTranslator` hold the logic,
`EDirectoryLdapConnector` / `EDirectorySchemaTranslator` specialise it. A subclass must override
`createSchemaTranslator()` and `createErrorHandler()` — returning `null` from the latter was a
real bug that NPE'd every search by DN.

- **`schema/AbstractSchemaTranslator`** (~2.6k lines) is where most behaviour lives: LDAP schema
  to ConnId schema, entries to `ConnectorObject`, ConnId values back to LDAP `Value`. Type
  decisions here are made by syntax OID, and read and write paths are **not** symmetric — a
  syntax declared `byte[]` by `toConnIdType` must also be listed in `isBinarySyntax`, or writes
  are stringified into `[B@...`.
- **`connection/`** — `ConnectionManager` per connector instance, `ServerConnectionPool` doing
  one-connection-per-server with failover, `ServerDefinition` parsing the multi-server config.
- **`search/`** — `DefaultSearchStrategy`, `SimplePagedResultsSearchStrategy` (RFC 2696, the
  usual one) and `VlvSearchStrategy`, chosen per search request, not at init.
- **`sync/`** — only `ModifyTimestampSyncStrategy` survives the fork. It hardcodes
  `CREATE_OR_UPDATE`, so **the connector can never report a deletion** via live sync;
  reconciliation is required for deprovisioning. Its token comes from the connector host's clock,
  not the server's, and every delta of a run carries the run's start token, so the tokens are
  **not precise**: a resource must not set `preciseTokenValue`, and a live sync task must not set
  `batchSize` (midPoint 4.10 `LiveSynchronizer.updateTokenValue`; README "Live synchronization").

ConnId gives each pooled connector instance its own configuration bean (because
`AbstractLdapConfiguration` does not implement `StatefulConfiguration`) and never hands one
instance to two threads, so instance state is effectively single-threaded. The one genuine
exception is `ConnectorBinaryAttributeDetector`, which the Apache Directory API calls from the
MINA I/O thread.

### eDirectory specifics

- `__ENABLE__` maps to `loginDisabled` **inverted**. `loginDisabled=FALSE` and an absent
  `loginDisabled` are the same state, so filters use `(!(loginDisabled=TRUE))` for enabled.
  For the same reason an empty `__ENABLE__` replace (midPoint removing `administrativeStatus`)
  **enables** the account. That is deliberate, not fail-open — the review flagged it, and it was
  decided to keep it (`test141ClearingEnableEnables`).
- `__LOCK_OUT__` is derived from `lockedByIntruder` **and** `loginIntruderResetTime`;
  `determineAttributesToGet` is overridden to request both, since ConnId only knows the one
  attribute `toLdapAttribute` maps it to.
- `isUserObjectClass` / `isGroupObjectClass` walk superior object classes and compare
  case-insensitively — derived classes are normal in migrated trees.
- Group membership is reciprocal: `member` on the group plus `groupMembership` on each member,
  and `equivalentToMe` when `manageEquivalenceAttributes` is set. The member writes happen in
  `postUpdate`, after the group's own `member` has been committed. eDirectory maintains
  `securityEquals` from `equivalentToMe` itself, but not `groupMembership` from `member` (checked
  on the rig). There is deliberately no rollback: a failing member write does not stop the loop,
  and one exception at the end names every member left without `groupMembership`. A retry
  completes the change, because the permissive modify control (`usePermissiveModify=auto`,
  advertised by eDirectory 9.3) makes repeating the adds and removes succeed. A member *replace*
  is refused in `addAttributeModification`, before the group is written.
- `uidAttribute` defaults to `GUID`, a binary attribute, so `resolveDn` → `searchSingleEntry`
  runs on every update, rename and delete.

## Bundle identity

`connector-parent` derives `ConnectorBundle-Name` from `${project.groupId}.${project.artifactId}`,
currently `com.evolveum.polygon.connector-edir`. midPoint builds each resource's configuration
schema namespace from that plus the connector class:

```
.../icf-1/bundle/{ConnectorBundle-Name}/{connectorType}
```

So **renaming the artifact invalidates the namespace in every deployed resource**. The artifact
was renamed from `connector-ldap` precisely because it collided with the connector-ldap Evolveum
ships inside the midPoint image, and ConnId refuses two bundles sharing name and version.
`TestMidPointIntegration.test000ConnectorIsDiscovered` asserts the deployed bundle still matches
what `resource-edir.xml` declares, and is the thing that will catch such a change.

Deploy the bundle jar only — never `connector-edir-<version>-sources.jar`, which
`maven-source-plugin` leaves alongside it and ConnId fails to parse at startup.

## Existing review

`docs/review/` holds a full code review — check it before re-deriving a finding. It re-verified
every finding of an earlier review (`fd4d1c4`, removed; `git show fd4d1c4:docs/review/<file>`)
against the tree at `540b355`, then read the code afresh: per-unit reports, cross-cutting passes,
`15-tls-hostname-verification.md`, `99-summary.md` (ranked top ten, what was fixed by which
commit) and `98-upstream.md` (which findings belong upstream, grouped into suggested PRs).

It is a **snapshot, not a live issue list**. What was fixed after `cc1e435`, which findings turned
out not to be defects, and what waits for a decision is in `99-summary.md` under "Fixed after
`cc1e435`". Line numbers drift; re-check a finding against the code before acting on it.

What the review established that is easy to get wrong:

- **TLS hostname verification was never performed** on api-all 2.1.7 — confirmed from the
  library and JDK sources. Upstream fixed it in `052c453` (api-all 2.1.9, MINA 2.2.10, JSSE
  endpoint identification), which this branch carries; `TestTlsServerIdentity` covers it.
  2.1.9 also removed `NoVerificationTrustManager`: the `allowUntrustedSsl` opt-out now clears
  the endpoint identification algorithm and installs a trust-all `X509TrustManager`.
- The README `connectorRef` OID step is needed: midPoint resolves `connectorRef` by stored OID
  only and never consults the filter (from midPoint 4.10.3 source, not a live test).
- Most failure-path defects in `search/`, `sync/`, `connection/` and the logging classes have been
  fixed since, each one also prepared for Evolveum as a local `pr/*` branch (see "Upstream PR
  branches" above). Still open of the ten: `formatLdapMessage` NPEs on a null diagnostic message.
- `SyncStrategy.java:170` reuses `{1}` and leaks nothing today. Fix it by dropping the argument,
  never by renumbering — renumbering creates a default-on full entry dump.

Reciprocal group membership has no rollback on partial failure, and that is by design (see
eDirectory specifics above).

Still open there: users of a nested group do not get the outer group's rights. Measured on the
rig (eDirectory 9.3): `groupMember` needs the `nestedGroupAux` class on both groups; eDirectory
then copies the inner group's `member` into the outer one and propagates the reciprocal
`groupMembership`, but writes no `equivalentToMe`. Rights flow only with the *user* in the outer
group's `equivalentToMe`; the review's fix, mirroring `groupMember` onto `equivalentToMe`, puts
the inner *group* there, which grants nothing because security equivalence is not transitive.
Doing it properly means maintaining the outer group's `equivalentToMe` for every nested user,
including later member changes of the inner group. Not decided.
