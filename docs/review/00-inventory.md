# 00 — Inventory

Re-review of the whole repository, seeded with the prior review in `fd4d1c4:docs/review/` (snapshot at
`fd4d1c4`). Since that snapshot, 16 commits (~670 insertions / 220 deletions, concentrated in
`edirectory/` and the tests) fixed an unknown subset of the prior findings; one prior finding was
wrong and reverted, and two were marked unverified. Each per-unit report therefore first
classifies every prior finding in its scope as **FIXED / STILL OPEN / WRONG**, then fresh-reads
the code for new findings.

Method: `git log --since='12 months ago' --oneline -- <path>` for churn; fork classification via
`git diff --quiet refs/remotes/upstream/master HEAD -- <file>` and
`git cat-file -e refs/remotes/upstream/master:<file>` (CLAUDE.md:28). Totals: 33 main classes
(~13.0k LOC), 5 test classes (~1.4k LOC).

**Fork classification of `src/main/java` (34 tracked files):** 18 byte-identical to upstream,
10 differing (fork logging/renames only), 5 fork-only (all of `edirectory/`), 1 deleted since the
12-month window opened (`LdapSchemaTranslator.java`). Bugs in identical files belong upstream
(see `98-upstream.md` in this directory once written).

**Static analysis:** none configured (no spotbugs/pmd/checkstyle/errorprone in `pom.xml` or
inherited from `connector-parent`). `mvn dependency:analyze` reports only two test-scope unused
declarations (`slf4j-simple`, `connector-framework-contract`) — same as the prior review, benign.
Not repeated below as findings.

## Units

| # | unit | purpose (1 line) | files | LOC | commits 12mo | risk |
|---|---|---|---|---|---|---|
| 01 | core-connector | ConnId operations: CRUD, sync plumbing, what midPoint sees when LDAP fails | `AbstractLdapConnector` 2244, `ErrorHandler` 179, `ReconnectException` 18, `package-info` 17 | 2458 | 6 | H — every failure path terminates here; prior blockers #2 #3 #4 |
| 02 | core-config | Configuration bean, security defaults, LDAP constants, GuardedString wrapper | `AbstractLdapConfiguration` 1329, `LdapConstants` 112, `schema/GuardedStringValue` 45 | 1486 | 6 | H — `allowUntrustedSsl` default (#6), credential storage |
| 03 | schema | LDAP↔ConnId schema translation, entry↔ConnectorObject, value conversion, filter base | `AbstractSchemaTranslator` 2635, `LdapFilterTranslator` 444, `SystemSchemaLoader` 213, `ReferenceAttributeTranslator` 187, `AssociationHolder` 94, `ScopedFilter` 90, `LdapObjectClasses` 56, `AttributeHandler` 30 | 3749 | 4 | H — largest unit, type decisions by syntax OID, read/write asymmetry; 7/8 files upstream-identical |
| 04 | connection | Pooling, multi-server failover, connection lifecycle, binary detection from MINA thread | `ServerConnectionPool` 719, `ServerDefinition` 606, `ConnectionManager` 452, `ConnectorBinaryAttributeDetector` 43 | 1820 | 5 | H — prior blockers #5 #6, socket/TLS leaks under `runAsStrategy=bind` |
| 05 | edirectory | The fork's only product: eDirectory behaviour, reciprocal groups, `__ENABLE__`/`__LOCK_OUT__` | 5 classes: 414, 221, 113, 100, 51 | 899 | 20 | H — heaviest churn (12 of the 16 post-review commits); known-open compensation issue |
| 06 | search-sync | Search strategies (paged, VLV), the surviving timestamp sync | 4 `search/` + 2 `sync/` classes: 348, 368, 346, 229, 191, 190 | 1672 | 2 | H — silent truncation (#9), referral loop (#7), sync can never emit DELETE |
| 07 | util-logging | LDAP utility layer, operation/connection logging | `LdapUtil` 675, `ConnectionLog` 187, `OperationLog` 96 | 958 | 2 | H — cursor leak (#3), diagnostics that vanish at ERROR level |
| 08 | tests-build | Live test suites, test support, resources, `pom.xml`, docker rig | 5 test classes 1439 + 3 resources + `pom.xml` + `docker/` (compose, README, `rig`) | ~2500 | 44 | M — blast radius mostly test-only, but purge safety and bundle packaging matter; `.DS_Store` tracked-and-ignored in `src/main/resources` (packaged into the jar?) |

## Not under review as units

- `target/`, IDE files, `.github/` (prior review found the Copilot instructions wrong; they have
  since been replaced by CLAUDE.md — commit `540b355`).
- `src/main/resources/com/evolveum/polygon/connector/ldap/ad/Messages.properties` — deleted since
  the prior review; its drift finding is CLOSED by deletion (verify in 08).

## Prior-review claims needing special attention

1. **Unverified: no TLS hostname verification in api-all 2.1.7** (`ServerConnectionPool.java:455`
   claim) — to be settled offline in Phase 3 by reading the jar's sources from `~/.m2`.
2. **Unverified: README migration step 4 (`connectorRef` OID strip)** — needs a live midPoint;
   will be re-derived from code/docs only and stay flagged if not settleable.
3. **Known-open, carried forward not re-discovered:** no `DELETE` from live sync; reciprocal
   membership without compensation (`EDirectoryLdapConnector.postUpdate`); silent wizard
   discovery (`DiscoverConfigurationOp` behind `//@Override`).
