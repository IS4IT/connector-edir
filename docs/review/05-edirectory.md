# 05 — eDirectory

`src/main/java/com/evolveum/polygon/connector/ldap/edirectory/` — 5 files:
`EDirectoryLdapConnector.java` (414 lines), `EDirectorySchemaTranslator.java` (221),
`EDirectoryLdapConfiguration.java` (113), `EDirectoryLdapFilterTranslator.java` (100),
`EDirectoryConstants.java` (51).

**Fork classification: all 5 files are FORK-ONLY** (`git cat-file -e refs/remotes/upstream/master:<path>`
fails for each). Every finding below is therefore `[fork]`; none is upstream material.

This unit took 12 of the 16 commits since the prior snapshot (`fd4d1c4..HEAD`): 9775a0a, 368669c,
b869051, 4629d44, 27e74b8, cf42754, eefd2c9, c00de6e, 95ab434, 19d0847, d63a42b, 8f050dc. The
post-review churn was verified by re-reading every file in full and re-diffing
(`git diff fd4d1c4..HEAD -- <file>`), not from the commit messages alone.

## Prior findings — disposition

Prior report `fd4d1c4:docs/review/05-edirectory.md`: 7 major + 7 minor = 14 findings.
**10 FIXED, 4 STILL OPEN, 0 WRONG.**

| prior finding (old loc) | status | evidence |
|---|---|---|
| reciprocal membership writes in `postUpdate` with no compensation; partial failure cannot be repaired by retry (EDirectoryLdapConnector:303) | **STILL OPEN** (known-open, carried forward — not a new discovery) | `updateGroupMemberShip` (:303-307) → `addGroupMemberShipModifications` (:317-332) still issues one `modify()` per member inside a plain loop with no catch (:323-331); `postUpdate` (:261-294) runs after the group's own `member` was already committed at `AbstractLdapConnector.java:1369` (→ `postUpdate` call at :1371). First failing member aborts with members 1..N-1 written; midPoint's retry re-commits the same ADDs and dies on attributeOrValueExists(20) |
| `isGroupObjectClass` exact name match while `isUserObjectClass` walks superiors — derived group classes lose all reciprocal writes (EDirectorySchemaTranslator:133) | **FIXED** — b869051 | `isGroupObjectClass` now delegates to `matchesConfiguredClass` (:132-134), which walks `getSuperiors()` recursively and compares `equalsIgnoreCase` (:141-154); both call sites now pass the `ObjectClass` object, not `getName()` (EDirectoryLdapConnector.java:122 and :271) |
| `__LOCK_OUT__` derived from `loginIntruderResetTime` never put into the search request — locked accounts read as unlocked when the client supplies attributesToGet (EDirectorySchemaTranslator:105) | **FIXED** — 19d0847 | `determineAttributesToGet` override (:191-201) appends `lockedByIntruder` + `loginIntruderResetTime` for user classes before delegating; base `determineAttributesToGet` appends `additionalAttributes` raw in both branches (AbstractSchemaTranslator.java:2229-2232 and :2286-2288), so the fix covers getObject/search/sync (`ModifyTimestampSyncStrategy.java:99` routes through the same override). Verified against the read path: `extendConnectorObject` (:107-115) needs exactly those two attributes |
| `isBinarySyntax` missing Octet List and Replica Pointer — `byte[]` values written as `[B@…` (EDirectorySchemaTranslator:166) | **FIXED** — 4629d44 | `isBinarySyntax` (:209-214) now lists all three OIDs that `toConnIdType` declares `byte[]` (:175-178): NETADDRESS …5.1.12, OCTET_LIST …5.1.13, REPLICA_POINTER …5.1.16. Cross-check vs `toConnIdType`/`SYNTAX_MAP` in AbstractSchemaTranslator (unit 03's file, read for this purpose): the base map declares byte[] for AUDIO, BINARY, BIT_STRING, CERTIFICATE, CERTIFICATE_LIST, CERTIFICATE_PAIR, JPEG, OCTET_STRING (:2482-2518) plus three AD syntaxes and "OctetString"; the base `isBinarySyntax` switch (:1132-1148) covers all of those except **AUDIO (1.3.6.1.4.1.1466.115.121.1.4)** and the AD syntaxes — see Notes. On an eDirectory tree no attribute realistically uses audio syntax, so the fork's own list is now complete |
| `__ENABLE__` fails open on empty replace delta (EDirectoryLdapConnector:94) | **NOT A DEFECT** — see note at the end of this cell | `EDirectoryLdapConnector.java:95`: `Objects.requireNonNullElse(SchemaUtil.getSingleReplaceValue(delta, Boolean.class), true)` unchanged. Bytecode of `connector-common-1.5.3.0-M3` `getSingleReplaceValue` confirmed: returns null when `valuesToReplace` is null **or empty**. An empty REPLACE delta on `__ENABLE__` (a delta meant to clear the flag) defaults to enabled and writes `loginDisabled=FALSE` — silently enabling a disabled account. None of the 16 commits touches this line. *Later decision: deliberate. Clearing `__ENABLE__` is what midPoint sends when `administrativeStatus` is removed from the shadow, and eDirectory reads an absent `loginDisabled` as enabled; upstream's `LdapConnector` treats it the same way. Documented in the code and covered by `test141ClearingEnableEnables`.* |
| `__ENABLE__=true` filter `(loginDisabled=FALSE)` vs read reporting absent `loginDisabled` as enabled (EDirectoryLdapFilterTranslator:56) | **FIXED** — 27e74b8 (+ 95ab434 tests) | true case now `(!(loginDisabled=TRUE))` (:55-63); equality against a non-present attribute is FALSE per RFC 4511 4.5.1.7, so the NOT matches never-disabled entries. All three loginDisabled states now agree across search filter, read (`extendConnectorObject` :101-106: absent→TRUE, FALSE→TRUE, TRUE→FALSE) and write (:94-105, plus `toLdapValue` negation :83-89 for the create path) |
| `discoverConfiguration()` unreachable dead code with commented-out block, dropped baseContext suggestion, paging list omitting "auto" (EDirectoryLdapConnector:313) | **STILL OPEN** | `AbstractLdapConnector` implements PoolableConnector, TestOp, SchemaOp, SearchOp, CreateOp, DeleteOp, UpdateDeltaOp, SyncOp — **no DiscoverConfigurationOp anywhere in src/main**, so ConnId never routes the call. The override with `@Override`-less annotated method (:340-386), the 22-line commented block (:349-371), the discarded `getRootDse()` round trip (:348), the hardcoded spr/vlv/none list without `PAGING_STRATEGY_AUTO` (:373-377) and the dead `addServerSpecificConfigurationSuggestions` hook (:394-397) are all still there |
| `__LOCK_OUT__` block unconditional in `extendConnectorObject` — groups carry an attribute absent from their ObjectClassInfo (EDirectorySchemaTranslator:103) | **FIXED** — cf42754 | early return `if (!isUserObjectClass(ldapObjectClass))` (:98-100) guards the whole `__ENABLE__`/`__LOCK_OUT__` block, matching `extendObjectClassDefinition` (:52-61) |
| password-constraint detection NPEs on null diagnostic / case-sensitive match (EDirectoryLdapConnector:174/:194/:214) | **FIXED** — d63a42b | `indicatesPasswordConstraint` (:190-192) null-guards and matches lower-cased. Residual: localised messages with no "password" substring still fall through to the generic handler (the fix suggestion's NDS error codes -215/-216/-222 were not implemented) — the stated failure mode (NPE hiding the real error) is gone |
| "LDAP entry created/modified successfully" logged on the failure-only path (EDirectoryLdapConnector:178/:198) | **FIXED** — d63a42b | now "Add of LDAP entry {0} failed" (:180) / "Modify of LDAP entry {0} failed" (:215); verified these hooks are failure-only (`AbstractLdapConnector.java:1084-1087`, :1689-1691), so the wording is accurate |
| case-sensitive object class match — `userObjectClass=inetorgperson` silently loses activation (EDirectorySchemaTranslator:127/:134) | **FIXED** — b869051 | `equalsIgnoreCase` in `matchesConfiguredClass` (:146) |
| `equivalentToMe` duplicated only for `member`, not for nested `groupMember` — reciprocal attributes drift for nested groups (EDirectoryLdapConnector:125) | **STILL OPEN** | `addAttributeModification` still duplicates onto `equivalentToMe` only under `delta.is(getGroupObjectMemberAttribute())` (:126-134); the `groupObjectGroupMemberAttribute` delta has no equivalence duplicate, while `postUpdate` (:283-291) does write reciprocal `groupMembership` for nested groups |
| `displayNameKey` has no message-catalog entry (EDirectoryLdapConnector:42) | **FIXED** — eefd2c9 | `src/main/resources/com/evolveum/polygon/connector/ldap/edirectory/Messages.properties` now defines `connector.ldap.edirectory.display=eDirectory Connector` |
| `getSuperiors()` streamed without null guard (EDirectorySchemaTranslator:130) | **FIXED** — b869051 | `matchesConfiguredClass` null-checks the superiors list before streaming (:149-152) |

## New findings

Found by fresh read of the current code, focusing on the 16 post-review commits
(`git diff fd4d1c4..HEAD -- <file>` reviewed hunk by hunk). **1 finding: 1 major, 0 blocker, 0 minor.**

- `major | src/main/java/com/evolveum/polygon/connector/ldap/edirectory/EDirectoryLdapConnector.java:277-280 (same pattern :286-289) | the "Replace of group members is not supported" guard runs in postUpdate — i.e. after `AbstractLdapConnector.update()` has already committed the group's `member` REPLACE at :1369 — so an unsupported REPLACE delta rewrites the group's member list (and, with manageEquivalenceAttributes, the duplicated `equivalentToMe` delta built at :131-132 commits a REPLACE of equivalences in the same modify) and *then* throws, leaving the directory with replaced membership, stale reciprocal `groupMembership` on every member, and a failed operation that midPoint cannot retry without repeating the identical destructive write | move the valuesToReplace check into `addAttributeModification`'s group branch (before any modification is built), so a REPLACE member/groupMember delta is rejected before the group is touched`

  The pre-commit/post-commit asymmetry is visible inside this one class: the `__LOCK_OUT__=true`
  "not supported" throw (:112-115) fires while building modifications, before anything is written —
  correct order; the member-replace check does the same check in the wrong place.

## Verified clean

Checked this pass and found no issue, recorded so it is not re-derived:

- **`__ENABLE__` three-way consistency** — search filter (`!(loginDisabled=TRUE)`), read (absent →
  TRUE), and write paths (update via `addAttributeModification` :94-105, create via `toLdapValue`
  negation :83-89) agree in all three loginDisabled states. No double negation: the update path
  writes `BOOLEAN_FALSE`/`BOOLEAN_TRUE` constants directly, bypassing `toLdapValue`.
- **`__LOCK_OUT__` derivation** — read path (:107-115) matches the filter translation
  (`AndNode(lockedByIntruder=TRUE, resetTime≥now)` vs read `resetTime > now` differ only at the
  exact boundary millisecond — no concrete failure); `LdapUtil.getBooleanAttribute`/`getTimestampAttribute`
  are null-safe and case-insensitive (LdapUtil.java:100-126); `acceptsFractionalGeneralizedTime()=false`
  (:217-219) matches eDirectory's NDS timestamp format used by `loginIntruderResetTime`.
- **`__LOCK_OUT__` unlock write** (:106-120) — rejects `true` before any modification is built
  (pre-commit, unlike the member-replace guard above); REPLACE-with-no-value delete of
  `loginIntruderResetTime` is the standard idiom and is exercised by the live unlock test.
- **`determineAttributesToGet` override composition** — works in both base branches (wildcard and
  explicit attributesToGet); duplicate `lockedByIntruder` entries when the caller also asks for
  `__LOCK_OUT__` are harmless in an LDAP attribute list.
- **eDirectory syntax OID constants** (EDirectoryConstants.java:35-48) — spot-checked against the
  Novell syntax table (…5.1.{0,6,12,13,14,15,16,17,19,22,23,25,26,27}); all correct.
- **`toConnIdType`/`isBinarySyntax` symmetry within the fork** — complete (see disposition above).
- **GUID / uid attribute** — `EDirectoryLdapConfiguration.recompute()` defaults `uidAttribute=GUID`
  (:105-111); GUID is standard Octet String syntax, covered by the base `isBinarySyntax`, so the
  `resolveDn` → `searchSingleEntry` round trip on every update/rename/delete reads and writes
  binary-safe. (The per-operation cost is a documented design consequence, not a bug.)
- **Password-classification leaks** — the new `modifiedAttributeNames` (:219-226) keeps decrypted
  values out of the exception message; the adjacent `LOG.error` with `dumpModifications` (:208-209)
  is safe for the password itself because `isSensitiveAttribute` masks the configured
  `passwordAttribute` (default `userPassword`).
- **`isSensitiveAttribute`-covered error paths** — `processModifyResult(Dn,…,LdapException)` (:238-247)
  null-guards `e.getMessage()` via the new helper.
- **Association handling** — the connector adds no association logic of its own; the
  `managedAssociationPairs` machinery in the base class is inert unless configured (per the prior
  summary's own adjudication), so nothing new arises in this unit.
- **`EDirectoryLdapConfiguration`** — all six properties carry `@ConfigurationProperty` (orders
  100-105) with display/help keys present in the bundled Messages.properties.

## Notes for cross-cutting passes

- **Base `isBinarySyntax` is still narrower than base `SYNTAX_MAP`** — unit 03's file,
  `AbstractSchemaTranslator.java:2482` declares AUDIO (1.3.6.1.4.1.1466.115.121.1.4) as `byte[]`,
  but the switch at :1132-1148 does not list it; the three `SYNTAX_AD_*` byte[] syntaxes
  (:2570-2572) are likewise absent from the switch. Not reachable through an eDirectory schema in
  practice, so it stays an upstream-side note (and the AD half is moot in this fork), but the
  symmetry rule CLAUDE.md states is still violated in the shared base.
- **Base fall-through exception message still dumps values** — `AbstractSchemaTranslator`'s
  neighbour `AbstractLdapConnector.processModifyResult(Dn,…)` at :1704-1705 builds the generic
  failure message with `dumpModifications(modifications)`. The eDirectory override fixes only the
  CONSTRAINT_VIOLATION+password case (:204-217); any *other* failing modify (e.g. a password
  rejection surfaced as UNWILLING_TO_PERFORM, or insufficientAccessRights on a modify carrying
  decrypted attribute values) falls through to the base message that midPoint persists. This is
  the still-open summary finding #10's location — the fork's fix narrowed it, did not close it.
- **Known-open carried forward (not re-ranked):** reciprocal group membership has no compensation
  on partial failure (`postUpdate` → `addGroupMemberShipModifications`, EDirectoryLdapConnector.java:303-332),
  as documented in CLAUDE.md and the prior summary.
- Two summary items marked unverified there (Apache API TLS hostname verification; README
  `connectorRef` OID) are outside this unit; nothing in the edirectory package affects them.
- The `synchronizationStrategy` dropdown fix (c00de6e) and the `allowUntrustedSsl` default revert
  (9775a0a) landed outside this package (configuration/messages) — verified only that
  Messages.properties now documents "none" or "modifyTimestamp" and
  `EDirTestSupport`/tests set `allowUntrustedSsl` explicitly; unit 02 should own their disposition.
