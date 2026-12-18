# 14 — Design drift (cross-cutting)

## Method

Every claim in the two documents of record (`CLAUDE.md`, `README.md`) was checked against the
current code, one by one: the fork classification (recounted with
`git diff --quiet refs/remotes/upstream/master HEAD -- <file>` / `git cat-file -e` over all 33
files under `src/main/java`), the build/test section (pom, surefire provider, target/ contents,
effective bundle manifest), the rig section (`docker/README.md` vs `docker/rig` and
`docker-compose.yml`), the architecture section, and the eDirectory specifics. The
`Messages.properties` catalogues were cross-checked against the `@ConfigurationProperty`
accessors with a script (72 accessors extracted, each checked for `display` and `help` keys in
the catalogue ConnId actually loads).

The two README migration steps that `99-summary.md` marks *unverified* (step 2, `ConnectorType`
deletion; step 4, the `connectorRef` OID) were re-derived from the midPoint version the rig
actually runs (4.10.3, per `docker/.env.example`) by reading that release's provisioning source
on GitHub — `ConnectorManager`, `ConnectorFactoryConnIdImpl`, `ResourceExpansionOperation`,
`ResourceTypeUtil` and `ConnectorSpec`. No live system was used; nothing was modified.

Prior status was taken from `fd4d1c4:docs/review/14-design-drift.md` (old pass) and the Documentation
theme of `fd4d1c4:docs/review/99-summary.md`, and each item re-checked on the current tree.

## Prior findings — current status

**Resolved since `fd4d1c4` (19 of 26 tracked items).** The old pass's two blockers and both of
its majors that were in scope are gone:

- **`connectorRef` OID (old blocker, README step 4) — FIXED and now verified.** Commit `1dc1aa0`
  added the strip-the-oid step. The mechanism checks out against midPoint 4.10.3 source: runtime
  connector resolution reads only `connectorRef.getOid()`
  (`ResourceTypeUtil.getConnectorOid`), goes to
  `ConnectorManager.getConnectorWithSchema(connOid)` → `repositoryService.getObject(ConnectorType.class, connOid)`
  (strict OID lookup), and `ResourceExpansionOperation.execute` "fails hard if `connectorRef`
  cannot be resolved". The filter stored alongside the reference is never consulted on the
  runtime path, so a stale OID is fatal and re-import cannot repair it (the export carries the
  stale `oid`). Step 2 demonstrably gives the connector a new OID — `addConnectorToRepo`
  nulls any framework-supplied OID and lets the repository generate one. Two caveats, neither
  fatal: (a) what remains unproven without a live system is only that *no* import/completion
  path rewrites a present-but-stale OID from the filter — every resolution path found is
  OID-only, so this is now strong inference, not fact; (b) the whole step presumes existing
  resources carry a resolved OID, which is how midPoint creates resources via the wizard.
- **`allowUntrustedSsl` silent flip (old blocker) — FIXED.** Default restored to `false`
  (commit `9775a0a`, `AbstractLdapConfiguration.java:99`); README, `docker/README.md:109-112`
  and both catalogues now agree, and the rig sets it explicitly (`EDirTestSupport.java:349`,
  `resource-edir.xml:70`).
- **`synchronizationStrategy` dropdown offering deleted strategies — FIXED** (`c00de6e`;
  `AbstractLdapConfiguration.java:951` now offers none/auto/modifyTimestamp only).
- **copilot-instructions findings (6) — MOOT.** `.github/copilot-instructions.md` was replaced
  by `CLAUDE.md` (commit `540b355`); the sync-token, no-DELETE, `setSearchStrategy()`,
  `releaseConnection()`, abstract-ErrorHandler and PermissiveModify claims are gone, and
  `CLAUDE.md` states the correct behaviour in each case. No stale references remain in tracked
  docs (only historical mentions inside `fd4d1c4:docs/review/` and IDE metadata in the tracked-but-
  ignored `.idea/workspace.xml`).
- **Also fixed:** derived group classes now walk superiors (`b869051`); the connector display
  name key exists (`eefd2c9`); the `test110SearchShadows` query is built from the configured
  object class (`1dc1aa0`); and all five `docker/README.md` drifts (healthcheck window,
  missing `rig seed`, destructive halves of `rig deploy`, purge scope, password coupling) and
  the README `-sources`-jar warning (`1dc1aa0`).

**Still open (7, all minor):**

`minor | docker/docker-compose.yml:28-30 | the header's own usage recipe says "mvn package && cp target/connector-*.jar docker/connectors/" but no docker/connectors/ exists, the compose file mounts the mp_connectors named volume instead, the glob would also copy the -sources jar it warns about, and the documented procedure is docker compose cp via rig deploy | doc: replace the two lines with the rig deploy command`

`minor | README.md:4 | "for the details" still points at Evolveum's page for the pre-fork connector (live, last modified Feb 2026, marked abandoned/unsupported): it says to map ri:entryUUID as __UID__ while this fork defaults uidAttribute to GUID, names the timeout property, documents configuration discovery, and lists sync strategies this build rejects | doc: keep the link but note what differs here, especially the ri:entryUUID advice, which breaks mappings against this fork's GUID default`

`minor | src/main/resources/.../edirectory/Messages.properties:155 | timestampPresentation.help still says 'Possible values: "unixEpoch", "string", default value: "unixEpoch"' while the code default is native (AbstractLdapConfiguration.java:457) and native is an allowed value (:1050) the help never mentions | doc`

`minor | src/main/java/.../AbstractLdapConfiguration.java:541 + edirectory/Messages.properties:220 | "Parameter is used solely in configuration discovery to compute configuration suggestions for managedAssociationPairs" now means "used nowhere": groupObjectClasses has no reader in src/main and the discovery it fed is unreachable | code: delete the property, or mark it IGNORED like referralStrategy`

`minor | src/main/java/.../AbstractLdapConfiguration.java:404-411 | changeLogBlockSize/changeNumberAttribute javadoc still reads as live changelog settings; the GUI says "(IGNORED)" (edirectory/Messages.properties:142,145) — the two still contradict each other | doc: mark them obsolete in the javadoc or drop them`

`minor | src/main/resources/com/evolveum/polygon/connector/ldap/Messages.properties | the base-package catalogue is packaged into the bundle but never loaded (ConnId loads only the catalogue next to the connector class, .../ldap/edirectory/), and its drift has widened: it still advertises sunChangeLog/openLdapAccessLog, claims uidAttribute defaults to entryUUID (this fork: GUID) and defines the dead connector.ldap.display key | code: delete it from the jar, or doc: state that edirectory/Messages.properties is the only live catalogue`

`minor | src/main/java/.../edirectory/EDirectoryLdapConnector.java:334-341 | discoverConfiguration()'s javadoc describes a live operation and carries an active @Override, but DiscoverConfigurationOp is still dropped from the implements clause, so ConnId never calls it and the wizard gets nothing — CLAUDE.md documents this honestly, the in-code doc does not | code: re-declare the interface or mark the method unreachable in its javadoc`

Also still open from the old pass, unchanged and untouched by any commit: `logging.properties`
is still packaged with `SLF4JBridgeHandler` while the pom comment (pom.xml:137-140) explains the
bridge was deliberately avoided — that was the old pass's pom/logging.properties minor and it
has not moved.

## New findings

`major | src/main/resources/com/evolveum/polygon/connector/ldap/edirectory/Messages.properties:272 | manageEquivalenceAttributes.help tells the administrator the toggle "Automatically manage[s] reciprocal attribute securityEquals on group members", but the code writes equivalentToMe on the group itself (EDirectoryLdapConnector.java:128-133 duplicates the member delta onto EDirectoryConstants.ATTRIBUTE_EQUIVALENT_TO_ME_NAME; securityEquals is defined at EDirectoryConstants.java:30 and never used, and EDirectoryLdapConnector.java:328 comments that eDirectory maintains securityEquals by itself) — both the attribute and the entry in the tooltip are wrong, and this is the help text midPoint renders (ConnectorFactoryConnIdImpl sets it verbatim); an operator auditing eDirectory rights on the strength of it looks for securityEquals on users and never finds what the toggle actually does — and equivalentToMe is the security-equivalence mechanism, so the mistake is not cosmetic | doc: reword to "automatically maintains equivalentToMe on the group for each member change" (Evolveum's own eDirectory page agrees: equivalentToMe is the group attribute, securityEquals the user one)`

`minor | CLAUDE.md:23-24 | "10 differ only by this fork's logging and renames" understates two of them: AbstractLdapConfiguration also differs by required=true flags on six properties and by the synchronizationStrategy allowedValues trim (both visible to midPoint as config-schema changes), and LdapConstants lost COMMON_ASSOCIATION_PAIRS outright; a developer resolving a cherry-pick conflict on those lines by preferring upstream's side would silently put the three deleted strategies back into midPoint's dropdown (chooseSyncStrategy throws for them) and resurrect a map nothing uses | doc: name the two files whose divergence is more than logging/renames`

`minor | src/main/resources/.../edirectory/Messages.properties:26 | connectionSecurity.help says 'Values: "ssl", "starttls"' while the annotation allows none/ssl/starttls (AbstractLdapConfiguration.java:613) and none is what a plain-LDAP deployment needs; an operator reading the tooltip never learns plaintext is available | doc: add "none"`

`minor | README.md:31-36 | step 2 says deleting the old ConnectorType "is required, not just tidy-up" without the condition it depends on: midPoint 4.10.3's discovery dedup (ConnectorManager.findRepoOid + compareConnectors) matches on framework + connectorType + host + connectorVersion and ignores the bundle name, so the new ConnectorType is suppressed only when old and new connector versions are equal — true for the in-place rename this README addresses (both builds are 3.9.3-SNAPSHOT), not for a version-bumped migration, where the new connector registers with the old ConnectorType left in place | doc: state the same-version condition (deleting it anyway is harmless, so no wrong action is available — this is precision, not a trap)`

## Verified clean

Checked and found accurate, recorded so it is not re-derived:

- **Fork classification.** Exactly 18 files byte-identical to `refs/remotes/upstream/master`,
  10 differing, 5 fork-only (all of `edirectory/`); total 33. The recipe in CLAUDE.md works as
  printed. (The characterization of the 10 is the only imprecision — finding above.)
- **Fork-local divergences.** `timeout` → `globalTimeout` (`AbstractLdapConfiguration.java`
  getter/setter); `port` is `Integer` with `required = true`; `DiscoverConfigurationOp` dropped
  from the implements clause with `testPartialConfiguration()` and `discoverConfiguration()`
  behind commented-out `//@Override` (`AbstractLdapConnector.java:147,154`) — so wizard
  discovery and the partial connection test really do nothing. The per-server `timeout=` key
  inside `servers=` is unchanged (`ServerDefinition.java:161` parses `"timeout"` defaulting to
  `getGlobalTimeout()`), exactly as README's rename note says.
- **Bundle identity.** The manifest of the built jar (`target/connector-edir-3.9.3-SNAPSHOT.jar`)
  reads `ConnectorBundle-Name: com.evolveum.polygon.connector-edir`, matching
  `${project.groupId}.${project.artifactId}` from `connector-parent`; the namespace formula
  `.../icf-1/bundle/{bundle}/{connectorType}` matches `ConnectorFactoryConnIdImpl`
  (`keyToNamespaceSuffix`) and is asserted by `TestMidPointIntegration.test000ConnectorIsDiscovered`
  against what `resource-edir.xml` declares. Deployment instructions name the bundle jar and
  warn about the `-sources` jar; `docker/rig` cmd_deploy skips it too.
- **eDirectory specifics.** `__ENABLE__` inverted: writes negate (`EDirectorySchemaTranslator.toLdapValue`),
  reads report absent `loginDisabled` as enabled (`extendConnectorObject`), and the enabled
  filter is `NotNode(loginDisabled=TRUE)` = `(!(loginDisabled=TRUE))`
  (`EDirectoryLdapFilterTranslator.java:61-62`), covering the absent case as CLAUDE.md says.
  `__LOCK_OUT__` derived from `lockedByIntruder` **and** `loginIntruderResetTime > now`
  (`extendConnectorObject`), with `determineAttributesToGet` overridden to request both
  (`EDirectorySchemaTranslator.java:191-201`). `isUserObjectClass`/`isGroupObjectClass` both
  walk superiors recursively and compare case-insensitively (`matchesConfiguredClass`).
  Reciprocal membership: `member` (+ `equivalentToMe` under the toggle) on the group in
  `addAttributeModification`, `groupMembership` written per member in
  `postUpdate` → `updateGroupMemberShip` → `addGroupMemberShipModifications`, no compensation
  on partial failure. `uidAttribute` defaults to `GUID` (`EDirectoryLdapConfiguration.recompute`),
  a binary non-DN attribute, so `resolveDn` → `searchSingleEntry` runs on every update, rename
  and delete (`AbstractLdapConnector.java:1140,1268,1981` → `:2061`).
- **Sync.** Only `ModifyTimestampSyncStrategy` and the interface survive; it hardcodes
  `SyncDeltaType.CREATE_OR_UPDATE` (:155) — no delete detection — and its token is
  `System.currentTimeMillis()` formatted as generalized time (:216), i.e. the connector host's
  clock, as CLAUDE.md says.
- **Search and connection.** `chooseSearchStrategy` runs per search request from the request's
  options; `ConnectionManager` holds one `ServerConnectionPool` per base context, each pool one
  connection per `ServerDefinition` with primary-first failover and `switchBackInterval`;
  `AbstractLdapConfiguration` has no `implements` clause (no `StatefulConfiguration`);
  `ConnectorBinaryAttributeDetector` implements the Apache `BinaryAttributeDetector` callback.
- **Build and tests.** Java 17 (`pom.xml:73-76`), `surefire-testng` provider declared
  (:93-98), no spotbugs/pmd/checkstyle/errorprone in this pom and none in
  `connector-parent` (checked on the Evolveum/polygon pom); `AbstractSchemaTranslator` is 2635
  lines (~2.6k); `target/` contains exactly the bundle and `-sources` jars the docs describe;
  `TestEDirectory#test145EnableFilterAgreesWithRead` exists; both suites skip on missing
  settings or unreachable servers and fail on rejected credentials (`EDirTestSupport` probes
  reachability with a plain TCP connect, then `connector.test()` fails loudly); settings are
  read off the classpath with system-property override (`EDirTestSupport.java:123,137`);
  `target/test-classes/test.properties` persists after deleting the source copy, as the
  mvn-clean caveat says; test objects are `test-<purpose>-<epoch millis>` (`RUN_ID` =
  `System.currentTimeMillis()`), the purge is container-, class- and shape-scoped, and
  `TestEDirTestSupport` covers the matcher serverless.
- **Rig.** Every `docker/README.md` statement checked against `docker/rig` and
  `docker-compose.yml` and found current: commands and their effects (including the destructive
  halves of `deploy` and the `-sources` skip), the service table, loopback-only 1:1 ports,
  healthcheck (real LDAPS query + version.properties marker, `start_period: 40m`) vs the
  rig's 60-minute wait, environment-only eDirectory configuration (`/startidm.sh` env dump
  under `INSTALL_ENGINE`), no bind mounts (seed LDIF inlined, jars via `docker compose cp`),
  tree survival via the `edir_config` volume with the `/var/opt/novell/eDirectory` warning,
  the "Could not find prompt ID" recovery, and the plaintext-LDAPS-only design with explicit
  `allowUntrustedSsl=true` against a `false` connector default (`AbstractLdapConfiguration.java:99`).
- **Configuration catalogue.** All 72 `@ConfigurationProperty` accessors (66 + 6) have both
  `display` and `help` keys in `edirectory/Messages.properties` — the catalogue ConnId loads
  (the one next to the connector class); `connector.ldap.edirectory.display` exists and matches
  `@ConnectorClass`; the `globalTimeout` keys exist; the sync-strategy help lists only
  none/modifyTimestamp. The 16 AD/OpenLDAP orphan keys left in the catalogue are inert (no
  accessor → midPoint never renders them) and were not counted as drift.
- **Copilot replacement.** `.github/copilot-instructions.md` is gone (540b355); the only
  "copilot" strings left are historical mentions in `fd4d1c4:docs/review/` and IDE metadata in the
  tracked-but-gitignored `.idea/workspace.xml` — no actionable leftovers.
