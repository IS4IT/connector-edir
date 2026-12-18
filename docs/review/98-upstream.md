# 98 — Upstream classification

Which standing findings belong in PRs to `Evolveum/connector-ldap` rather than local patches. Fork
classification method per CLAUDE.md (`refs/remotes/upstream/master`): 18 files byte-identical, 10
differing — all 10 verified this round to differ by logging/renames/dead-code only, except
`AbstractLdapConfiguration` (required flags, allowedValues trim — see the caveat at the end) and
`LdapConstants` (map deleted upstream-consumed) — and 5 fork-only (`edirectory/`). Every finding below
is in an identical or behaviourally-identical file, i.e. present upstream. Line numbers are this
tree's; they apply to upstream modulo the fork's rename hunks.

Not upstream (fork-only or fork-maintained, do not PR): everything in `edirectory/`
(member-REPLACE guard post-commit, `__ENABLE__` empty-REPLACE fail-open, nested `groupMember`
equivalence, reciprocal-membership compensation, discoverConfiguration javadoc), the tooltip and help
text drift in `edirectory/Messages.properties`, all tests/build/docker/docs findings, the `port`
unbox NPE (upstream's port is primitive `int`), the `required=true`/anonymous-bind mismatch (the
annotations are fork-added), and the `servers`-parse blank-value NPE (fork-flavoured default only).

## Prepared branches

Fixes made after this classification are prepared as local branches named `pr/*`, one per fix,
each on `refs/remotes/upstream/master` with its own test and `CHANGELOG.MD` entry. The list, with
the commit each mirrors, is in `99-summary.md` under "Fixed after `cc1e435`". None is pushed.

## Suggested PRs

**PR-A — searchSingleEntry must read the result code** (blocker)
`AbstractLdapConnector.java:2165` non-SUCCESS done → "not there" → UnknownUid → reconciliation
recreates; `:1122` read-after-create reports a committed create as not-found; `:2171` referral →
ConfigurationException instead of a per-object error. Inspect `getSearchResultDone()` after
`next()==false`; route non-SUCCESS through `processLdapResult`.

**PR-B — cursor cleanup: close first, finally always**
`LdapUtil.java:444` closeDoneCursor throws before close (masks two finally blocks, skips
returnConnection, leaks cursor); no try/finally around cursors in `DefaultSearchStrategy:84-178`,
`SimplePagedResultsSearchStrategy:107-216`, `VlvSearchStrategy:150-318` (releases at :181/:234/:338
outside try); `SimplePagedResultsSearchStrategy:321` NPE on null cursor; `ModifyTimestampSyncStrategy:139-178`
cursor closed on happy path only, handler RuntimeException escapes both close and return;
`SearchStrategy:178-182` executeSearch returns null on referral, callers dereference;
`SimplePagedResultsSearchStrategy:232` finishSearch unconditional (re-walks whole set); dead
`SyncStrategy.fetchEntry*/searchSingleEntry` leak cursors (:150-190).

**PR-C — connection lifecycle**
`ServerConnectionPool.java:435` failed bind closes nothing (setConnection at :444 after bind) —
socket+TLS+MINA thread per failed bind; `:625` runAs failure tears down the shared pooled connection
while leaking its own; `ConnectionManager.java:133-150` root-DSE block drops the connection on both
throw paths (real under runAs); `ServerConnectionPool:278` special connections hit
`IllegalStateException("probably a connector bug")` on the reconnect path; `ConnectionManager:422`
root DSE without supportedControl → NPE per search + re-fetch loop; `:418` copy-pasted "changelog"
message; `ServerDefinition.parse` no trim/drops unknown keys (`:142-143`), 0-based line numbers
(`ConnectionManager:91`), `downTimestamp` never cleared (`:442`), connect errors name the primary
(`ServerConnectionPool:490/:500`), bind failures rewrapped and retried against every replica —
intruder-lockout amplifier (`:442`).

**PR-D — TLS hostname verification** (two homes)
Connector-side (this repo, then upstream): wrap the cacerts trust managers in
`ServerConnectionPool.createTrustManager():448-462` with an X509ExtendedTrustManager that verifies the
leaf against the configured host after delegation. Library-side (Apache Directory): one line in
api-all's `addSslFilter()` — `sslFilter.setEndpointIdentificationAlgorithm("LDAPS")` (MINA 2.2.9
supports it; SunJSSE accepts the LDAP type). Evidence and the four-combination matrix:
`15-tls-hostname-verification.md`.

**PR-E — secrets redaction**
`AbstractLdapConnector.java:1065` create logs the decrypted entry at INFO (modify path guards it,
:1678); base `processModifyResult:1705` embeds decrypted values in the persisted exception for all
non-password-constraint failures; `AbstractSchemaTranslator.hashLdapPassword:1984-1996` cleartext
copies never zeroed; `ServerConnectionPool:525-533` bind-password copies; `ServerDefinition:160` +
`AbstractLdapConfiguration:227` per-server `bindPassword=` in a non-confidential `String[]` (needs an
upstream design decision — ConnId property types constrain the fix); `ConnectionLog.java:68` (+13
sites) gate isError → emit info (diagnostics vanish at ERROR); `:151` searchError shifted indexes;
`OperationLog` no Throwable overload (7 sites); `LdapUtil:278/:294/:314` logOperationError inverted
branches; `SyncStrategy:170` — **drop the `{3}` argument, do not renumber** (renumbering creates a
default-on full-entry dump).

**PR-F — ErrorHandler result-code mapping**
`ErrorHandler.java:152-156` SIZE/TIME_LIMIT → PermissionDeniedException; `:147-149`
OTHER/LOOP_DETECT → ConfigurationException. Routine eDirectory conditions become
access/credentials/configuration incidents.

**PR-G — paging correctness**
Empty page with live cookie ends complete (`SimplePagedResultsSearchStrategy:218`, `VlvSearchStrategy:329`)
— and the new referral-page variant lands in the same silent truncation (SPR `:180`, VLV `:267`):
`setCompleteResultSet(false)` on both; `SearchStrategy:149-151` no floor on pagingBlockSize (0 = "no
limit" per RFC 2696); `:326-332` getRemainingPagedResults ignores the offset; VLV contentCount `-1`
sentinel (`VlvSearchStrategy:250-254`); cookie/contextId replayed across a mid-search reconnect
(SPR `:114-122`, VLV `:157-165` — reset like the BUSY branch does); delete the shadowed
`SimplePagedResultsSearchStrategy:61` field before someone assigns it.

**PR-H — schema translator type safety**
Derive `isBinarySyntax` from `SYNTAX_MAP` (AUDIO `:2482` missing from the switch `:1132-1148` — the
residue of the fixed eDirectory blocker); align `toLdapIdentifierValue:941` (syntax list) with
`toConnIdIdentifierValue:1283` (list + HR flag) or Uid round-trips mangle; null `AttributeType` NPEs
in every filter node (`LdapFilterTranslator:154-441`); `ReferenceAttributeTranslator:30/:133/:148`
null name/target aborts whole searches; multi-pair collision `AbstractSchemaTranslator:322` +
dead duplicate check `:1676-1693`; O(N²) `saturateConnIdReferences:1611-1632`; `processObjectClasses:1944`
addAll per pass; misc NPEs (`:1167`, `:962`, `:2209/:2300`), first-exception rethrow `:881-887`,
`shouldValueBeIncluded` config write-back + null-baseContext NPE `:1791-1802`, `isBinaryAttribute`
STRING branch `:1190`, dead OctetString keying `:662/:2583`, EqualsFilter overload trap
(`LdapFilterTranslator:250-266`).

**PR-I — configuration hygiene**
Numeric validation (`AbstractLdapConfiguration:199` maximumNumberOfAttempts=0 defeats UID resolution;
pagingBlockSize; negative timeouts in `recompute():1300-1313`); missing message keys
(`host.blank`/`port.illegalValue`/`baseContext.invalidDn`); `CONF_PROP_NAME_AUX_OBJECT_CLASSES:585`
wrong constant + duplicate `order=63` (`:1209`); enum allowedValues for usePermissiveModify/useTreeDelete
(`:928-946`); null baseContext silently accepted (`:1252`); GSSAPI advertised but never implemented
(`:113`); dead properties still rendered (`changeLogBlockSize:1001`, `changeNumberAttribute:1011`,
`groupObjectClasses:541`, `checkAliveTimeout:744`); `getMemberOfAllowedValues:1160` live-array
write-back.

**PR-J — core error-path hardening**
`catch (Throwable)` hint-DN replay trio (`AbstractLdapConnector:1235/:1262/:1975` — swallows
everything, replay double-applies association writes) — catch stale-DN only; `connectionLog.success`
before result check (`:1080`, `:1687`) and deleteAttempt's missing log entry; create() try/finally
(`:1063-1145`); `initializeSchemaManager:339` never returns its connection; `syncStrategy` cache not
reset by `cleanupBeforeTest`/`schema()`/`dispose()` (`:1934`); objectClassViolation recovery matches
OpenLDAP message text (`:1434`); case-map/options/reference-skipped minors (`:1400`, `:868`, `:1165`).

**Design note (discussion, not a quick PR):** `ModifyTimestampSyncStrategy` hardwires
`CREATE_OR_UPDATE` (upstream has other strategies; this fork does not), derives its token from the
connector host's clock (`:216`), sends the scan-start token with every delta (`:160` — verify midPoint's
per-delta token persistence before raising), and ignores the handler's `false` (`:167`).

## Caveat for cherry-picks

`AbstractLdapConfiguration` diverges from upstream by more than logging: `required=true` on six
properties and the narrowed `synchronizationStrategy.allowedValues` (c00de6e), plus the `port`
`Integer` change and `globalTimeout` rename. A cherry-pick of any PR-I hunk that resolves conflicts by
preferring upstream's side would restore the three deleted strategies to midPoint's dropdown. Same for
`LdapConstants` (COMMON_ASSOCIATION_PAIRS deleted). CLAUDE.md's "differ only by logging and renames"
understates these two files — flagged as a documentation minor in `14-design-drift.md`.
