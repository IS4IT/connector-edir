# 99 — Summary

Fourteen reports this round: eight per-unit, five cross-cutting, one dedicated verification. The prior
review (`fd4d1c4:docs/review/`, snapshot at `fd4d1c4`) was used as a checklist: every one of its findings in
scope was re-verified against current HEAD, then the code was fresh-read for new defects. Raw tallies
from the unit reports: **112 prior items tracked — 29 fixed or mooted by the 16 post-review commits,
82 still open, 1 half-fixed, 0 wrong** — plus **27 new findings (1 blocker confirmed, 6 major, 20 minor)**.
After deduplication (several units re-recorded summary-theme items the old unit lists had lacked):

**6 blockers, ~35 majors, ~70 minors stand.** The per-unit reports are the authoritative list; this
file groups, ranks and adjudicates. Which findings belong upstream: `98-upstream.md`.

## Verdict

The 16 commits since the snapshot did real work — ten of the fourteen prior eDirectory findings are
closed, the test purge is safe, the documentation now matches the code, and the two security-relevant
defaults are right again. But the fixes landed almost entirely in the fork's own package (`edirectory/`)
and the tests. Not one commit touched `search/`, `sync/`, `LdapUtil`, `ConnectionLog`, `OperationLog`,
the connection package or the bulk of `AbstractLdapConnector` — so the prior review's central verdict
survives essentially unchanged: **on error, the code leaks the resource, masks the original exception,
and reports the operation as something other than what happened**, and the failure class that matters
most — midPoint's picture of the directory diverging from the directory — is still open at five
independent points.

The single most consequential event this round is that the one claim the prior review could not
verify is now **confirmed with library sources**: TLS hostname verification is never performed on this
stack, in any configuration. The obvious fix for the old #6 (restoring `allowUntrustedSsl=false`,
since done) does not close it — any certificate from any CA in the JVM trust store, for any subject,
is accepted for the eDirectory host, and bind credentials travel over that channel.

## The ten to fix first

Ranked by severity, then by how much of the system the failure touches.

| # | what breaks | where | sev |
|---|---|---|---|
| 1 | **TLS hostname verification never happens** — confirmed against api-all 2.1.7 / mina-core 2.2.9 / JDK sources: `addSslFilter()` sets only ciphers and protocols, `SslFilter.identificationAlgorithm` stays null, SunJSSE gates identity on it. Even `allowUntrustedSsl=false` accepts any time-valid certificate chaining to any JVM trust anchor, for any subject. Bind DN, bind password and all password changes ride it | `report 15` (evidence); `ServerConnectionPool.java:448-462` (fix site) | blocker |
| 2 | any non-SUCCESS `SearchResultDone` is read as "entry not there" → `UnknownUidException` → shadow marked dead → reconciliation re-creates the account. The read-after-create twin reports a committed create as not-found | `AbstractLdapConnector.java:2165`, `:1122` | blocker |
| 3 | every failed bind leaks a socket, TLS session and MINA processor thread (`closeServerConnection` runs before `setConnection`, so it closes nothing); the runAs variant additionally tears down the **shared pooled** connection while leaking its own. midPoint retries failed binds | `connection/ServerConnectionPool.java:435`, `:625` | blocker |
| 4 | a `referral` result code falls through with no `break`: the identical search is re-sent up to 10 times, every entry re-delivered each round, then it dies with a cause-less "Maximum number of attempts exceeded". eDirectory returns referrals routinely for non-local partitions | `search/DefaultSearchStrategy.java:145` | blocker |
| 5 | `closeDoneCursor` throws *before* `cursor.close()`: a not-DONE cursor leaks with no ABANDON, the throw masks the real exception from two `finally` blocks, and `returnConnection` is skipped — on the `resolveDn` path of **every** update, rename and delete | `LdapUtil.java:444`; masking at `AbstractLdapConnector.java:2187`, `SimplePagedResultsSearchStrategy.java:321` | blocker |
| 6 | every account creation logs the new password in cleartext at INFO — `processEntryBeforeCreate` decrypts at :1057, the whole decrypted `Entry` is logged at :1065. The modify path guards exactly this; create does not | `AbstractLdapConnector.java:1065` | blocker |
| 7 | `formatLdapMessage` NPEs on a null diagnostic message (protocol-optional; d63a42b's own commit documents the condition as real), replacing every classified ConnId exception with an NPE on all result-code error paths | `LdapUtil.java:324` | major (new) |
| 8 | an empty page — or a referral page — with a live cookie/remaining entries ends the search reporting `completeResultSet=true`; reconciliation treats every unfetched account as deleted | `SimplePagedResultsSearchStrategy.java:218`, `:180`; `VlvSearchStrategy.java:329`, `:267` | major |
| 9 | non-password modify failures embed the post-decryption attribute values in the ConnId exception message, which midPoint persists in the shadow result and renders in GUI/audit. d63a42b fixed only the eDirectory password-constraint case; the base-class fall-through at :1705 remains | `AbstractLdapConnector.java:1705` | major |
| 10 | `__ENABLE__` fails open: an empty REPLACE delta on `__ENABLE__` (a delta meant to clear the flag) defaults to enabled and writes `loginDisabled=FALSE` — silently re-enabling a disabled account. Bytecode-verified `getSingleReplaceValue` returns null on empty | `edirectory/EDirectoryLdapConnector.java:95` | ~~major~~ not a defect — later decided deliberate, see `05-edirectory.md` |

Just missing the cut: the postUpdate member-REPLACE guard that fires *after* the destructive write was
committed (`EDirectoryLdapConnector.java:277-280`); two `managedAssociationPairs` on one subject class
silently colliding (`AbstractSchemaTranslator.java:322`); secondary-server `bindPassword=` sitting in
cleartext in the midPoint resource (`AbstractLdapConfiguration.java:227` via `ServerDefinition.parse:160`).

## Fixed since the last review

All 16 commits between `fd4d1c4` and HEAD are accounted for; none touched `search/`, `sync/`,
`connection/`, `LdapUtil`, `ConnectionLog`, `OperationLog`, `ErrorHandler`, or the bulk of
`AbstractLdapConnector`/`AbstractSchemaTranslator`.

| commit | what it fixed |
|---|---|
| `9775a0a` | **blocker**: `allowUntrustedSsl` default restored to `false` (the default half of prior #6) |
| `4629d44` | **blocker** (eDirectory trigger): `isBinarySyntax` now covers NetAddress, Octet List, Replica Pointer — no more `[B@…` writes on eDirectory trees |
| `368669c` | **blocker**: test purge matched any `cn=test-*`; now exact generated shape, DN-compared, fail-closed |
| `d63a42b` | eDirectory error-result block: "created/modified successfully" logged on failures, password-detect NPE, case-sensitive match, decrypted values in the CV exception message |
| `27e74b8` + `95ab434` | `__ENABLE__` filter, read and write now agree in all three `loginDisabled` states (`(!(loginDisabled=TRUE))`) |
| `19d0847` | `__LOCK_OUT__` attributes requested when the client supplies `attributesToGet` — locked accounts no longer read as unlocked |
| `b869051` | `isGroupObjectClass` walks superiors case-insensitively (derived group classes no longer lose reciprocal writes); superiors null guard |
| `cf42754` | `__ENABLE__`/`__LOCK_OUT__` attached to user object classes only |
| `c00de6e` | `synchronizationStrategy` dropdown no longer offers the three deleted strategies |
| `eefd2c9` | connector display name exists in midPoint |
| `1dc1aa0` | README: `connectorRef` OID step added (see below — now verified), `globalTimeout` rename documented, docker/README drift corrected, `test.properties.example` claim fixed, test110 query de-hardcoded |
| `c739479` | test lifecycle: XML escaping, blank property guard, probe timeouts, midPoint-suite purge, `@AfterClass` dispose (midPoint suite only) |
| `ddb9c24` | midPoint JSON read per object — test000 false-alarms and test010's vacuous guard gone |
| `8f050dc` | DN comparison in test120 |
| `540b355` | stale Copilot instructions replaced by CLAUDE.md — six documentation findings mooted |

**Both previously-unverified claims are settled.** (a) TLS hostname verification — **CONFIRMED**, see
#1 and `15-tls-hostname-verification.md`. (b) the README `connectorRef`-OID step — the mechanism was
derived from midPoint 4.10.3 source: runtime resolution is a strict OID lookup (`ResourceTypeUtil` →
`ConnectorManager`), the filter is never consulted, and step 2 demonstrably mints a new OID. Residual
caveat (no live system): that no import path rewrites a present-but-stale OID is now strong inference,
not fact (`14-design-drift.md`).

## Fixed after `cc1e435`

This review is a snapshot; these commits came after it. Each has a test that fails without it.
The `pr/*` branch named is a local, unpushed branch on `refs/remotes/upstream/master` carrying the
same fix for Evolveum, with its own test and a `CHANGELOG.MD` entry.

| commit | what it fixed | upstream branch |
|---|---|---|
| `03d85b9` | top-ten #2: a failed single-entry search read as "not found" | `pr/search-single-entry-result-code` |
| `f779b0a` | top-ten #5: `closeDoneCursor` throwing from `finally` | `pr/close-done-cursor` |
| `3b70f88` | top-ten #6: new password logged in cleartext on create | `pr/no-password-in-add-log` |
| `61dd4f4` | top-ten #3: failed bind leaking its connection; runAs tearing down the pooled one | `pr/close-failed-bind-connection` |
| `2d56a3c` | top-ten #4 and #8: referral re-sent until the attempt limit; truncated searches reported complete | `pr/search-completeness` |
| `32d8755` | time/size limits and "other" mapped to the wrong ConnId exception | `pr/error-classification` |
| `fd479e3` | `ConnectionLog` logging failures below the level it checks | `pr/connection-log-levels` |
| `e330e30` | live sync ignoring a handler's `false`; final token after an early stop | `pr/sync-handler-stop` |
| `709b61b` | member writes stopping at the first failure; member REPLACE refused before the group is written | fork-only |
| `8c77fe2` | add and modify logged as successful before the result was checked | `pr/log-success-after-result` |
| `f800d49` | `pagingBlockSize` below 1 accepted | `pr/paging-block-size-positive` |
| `ae00d79` | a completed paged search "finished" with a new search, reading every entry twice | `pr/paged-search-finish` |
| `c8fa0cc`, `133e3b8` | search and live sync left running, connection kept, when the handler or conversion threw | `pr/abandon-search-on-failure` |
| `07cfc33` | root DSE without `supportedControl` NPE'd every search | `pr/root-dse-without-controls` |
| `2380b22` | `servers` keys and values not trimmed: `host = x` silently duplicated the primary | `pr/server-definition-trim` |
| `ae05dba` | validation keys without text; missing port NPE (fork-only); base context not parsed as a DN | `pr/validation-messages` |
| `3448b7f` | password hash salt from a clock-seeded `Random`: one salt per millisecond (CodeQL `java/insecure-randomness`; `03-schema.md` had called it not a defect) | `pr/password-salt-securerandom` |

The branches are independent of each other. `pr/validation-messages` and
`pr/paging-block-size-positive` both add `TestConfigurationValidation.java`, and
`pr/abandon-search-on-failure` touches lines that `pr/sync-handler-stop` and `pr/paged-search-finish`
also change, so merging them one after another conflicts unless they are stacked.

Re-checked and settled without a code change:

- **#9** (decrypted values in the modify exception) is not a defect: verified live, the value shows
  as `..hidden.value..`.
- **#10** (`__ENABLE__` empty REPLACE) is deliberate, see `05-edirectory.md`.
- **Reciprocal membership retry** does not fail with "value exists": eDirectory 9.3 advertises the
  permissive modify control and `usePermissiveModify=auto` uses it.
- **Null `AttributeType` in filters** (`03-schema.md`) is overstated: unknown attributes already
  raise `IllegalArgumentException`, and every wildcard and range filter refuses `__NAME__`. Left are
  `NOT(__NAME__ absent)` and the virtual association attribute, neither of which this fork uses.
- **The nested-group fix** the review proposes grants nothing; see CLAUDE.md. Not decided.
- **CodeQL `java/potentially-weak-cryptographic-algorithm`** (SHA-1 and MD5 in `hashBytes`): dismissed
  as won't fix. They are the `{SSHA}`/`{SMD5}` LDAP password formats, used only when
  `passwordHashAlgorithm` asks for them; eDirectory should keep the default `none` (README,
  "Passwords").

Still open, of the ten: **#7**, `formatLdapMessage` NPE on a null diagnostic message
(`LdapUtil.java:322`).

Open and waiting for a decision: the `create()` connection leak when association updates fail
after the add (needs runAs, `managedAssociationPairs` and a client-supplied uid at once); duplicate
auxiliary object classes from `processObjectClasses` with `alternativeObjectClassDetection` (the fix
changes what `__AUXILIARY_OBJECT_CLASS__` reports); empty add or remove value lists, which reach the
server as an `add` without values (refused) or a `delete` without values (removes every value);
per-server `bindPassword=` in plain text in `servers`; `hashLdapPassword` cleartext copies.

## By theme

**Failures reported as success or as the wrong thing** — #2, #7, #8 above, plus: `connectionLog.success`
written before the result code is checked (add `:1080`, modify `:1687`; delete is correctly ordered);
`searchSuccess` logged for `REFERRAL`/`INSUFFICIENT_ACCESS_RIGHTS` (`SearchStrategy.java:204-210`);
`SIZE_LIMIT_EXCEEDED`/`TIME_LIMIT_EXCEEDED` → `PermissionDeniedException` and `OTHER`/`LOOP_DETECT` →
`ConfigurationException` (`ErrorHandler.java:152-156`, `:147-149`); a referral during `resolveDn`
becomes a `ConfigurationException` (`:2171`); live sync wraps every `LdapException` as
`ConnectorIOException`, bypassing the error handler entirely (`ModifyTimestampSyncStrategy.java:174`);
`handler.handle()` returning false (ConnId "stop") is ignored (`ModifyTimestampSyncStrategy.java:167`).

**Resource leaks** — #3, #5 above, plus: no try/finally around the cursor in any strategy — a throwing
midPoint handler abandons nothing and skips `returnConnection` (real under `runAsStrategy=bind`);
`ModifyTimestampSyncStrategy` closes its EntryCursor on the happy path only — a RuntimeException from
translation or the midPoint handler escapes *both* `closeCursor` and `returnConnection`
(`ModifyTimestampSyncStrategy.java:139-178`); the root-DSE bootstrap drops the connection on both throw
paths (`ConnectionManager.java:133-150`); create() misses its association path among five release
points (`:1105-1110`); `executeSearch` returns null after swallowing `LdapReferralException` and its
callers dereference (`SearchStrategy.java:178-182`).

**Secrets** — #6, #9 above, plus: bind password copied into an uncleared `String` and never-wiped
`byte[]` (`ServerConnectionPool.java:525-533`); `hashLdapPassword` likewise
(`AbstractSchemaTranslator.java:1984-1996`); per-server `bindPassword=` in a non-confidential `String[]`
so secondary-server passwords sit in the midPoint resource in cleartext
(`AbstractLdapConfiguration.java:227`); whole-entry INFO dumps on search paths would leak any password
attribute that ever enters `attributesToGet` (`SearchStrategy.java:200`, `AbstractLdapConnector.java:2144`).
**The standing trap, re-verified:** `SyncStrategy.java:170` reuses `{1}` and leaks nothing today —
fix it by *dropping* the argument, never by renumbering.

**Diagnostics that vanish** — every `ConnectionLog.error*` gates on `isError()` then emits via
`LOG.info()`: at ERROR level, the level an operator picks to watch for failures, bind/add/modify/delete/
search errors leave no trace (`ConnectionLog.java:68` + 13 siblings). `searchError`'s indexes are
shifted so the logged error carries no error text (`:151`). `OperationLog` has no Throwable overload —
stack traces discarded at seven sites. Inverted null branches in all three `logOperationError`
overloads (`LdapUtil.java:278/:294/:314`). Multi-key sort controls log garbled (`LdapUtil.java:552`,
new).

**eDirectory semantics** — #10 above, plus: reciprocal group membership has no compensation on partial
failure and runs after the group's `member` was committed (known-open, `EDirectoryLdapConnector.java:303-332`);
the member-REPLACE guard fires post-commit (new, `:277-280`); `equivalentToMe` is duplicated for `member`
but not for nested `groupMember` (`:126-134`); the `manageEquivalenceAttributes` help text names the
wrong attribute on the wrong entry — `securityEquals` on members instead of `equivalentToMe` on the
group (`edirectory/Messages.properties:272`, new); wizard discovery silently does nothing
(known-open, `:340-386`).

**Consequences of the fork's deletions** — unchanged: no `DELETE` from live sync (hardwired
`CREATE_OR_UPDATE`), sync token from the connector host's clock, `ReconnectException` never constructed
(four dead `instanceof` branches; `maximumNumberOfAttempts` itself is live), `DiscoverConfigurationOp`
behind commented-out `//@Override`, `changeLogBlockSize`/`changeNumberAttribute`/`groupObjectClasses`
dead but still rendered in the UI.

**Cross-use state (not thread races)** — the ConnId single-threaded model was re-verified and holds;
the detector's MINA-thread read was adjudicated clean with the happens-before reasoning recorded. Two
real cross-*use* defects: a mid-search timeout replays connection A's paged cookie/VLV contextId on
fresh connection B (fail or duplicate page 1; the in-code TODO flags it only on the dead branch —
`SimplePagedResultsSearchStrategy.java:114-122`, `VlvSearchStrategy.java:157-165`), and the cached
`syncStrategy` pins the pre-`test()`/`schema()` translator, so after a test-connection + schema re-read,
live sync translates with the stale schema while searches use the fresh one (`AbstractLdapConnector.java:1934`,
`:215-218`, `:482-483`, `dispose():2216-2218`).

**Tests, build, rig** — the purge is now safe end to end (verified including the serverless matcher
tests). Remaining: `test000Schema` asserts a condition ConnId makes impossible, so the bug class it
exists to catch (unknown Novell syntax → silent String) passes (`TestEDirectory.java:121`, new);
TestEDirectory still has no `@AfterClass` dispose (half-fixed by c739479); credentials travel as HTTP
Basic and `<clearValue>` over the `http://` URL the example ships; `mvn verify -Pdependencytrack`
uploads nothing and exits 0 (`parentName` self-parenting, unpinned cyclonedx); the root
`Messages.properties` is never loaded and has drifted; `logging.properties` names a bridge the pom
deliberately omits; four docker/rig robustness details (compose header recipe, `mp_init` exits 0 on
sql failure, rig deadline reset on recovery, `.env` sourced by bash); `.DS_Store` in the resources root
ships in the jar when built on a Mac (untracked, machine-local — the inventory's "tracked" premise was
wrong); `lockAccount` cannot do starttls; test200Sync's token is client-clock-based and fails against a
lagging remote eDirectory.

**Documentation** — prior drift largely repaired by `1dc1aa0`/`540b355`. New/remaining: the
`manageEquivalenceAttributes` tooltip (above); README still links Evolveum's pre-fork page whose
`ri:entryUUID`-as-`__UID__` advice breaks against this fork's GUID default; README step 2's
"required" holds only for same-version migrations; `connectionSecurity` help omits `none`;
`timestampPresentation` help contradicts the native default; CLAUDE.md's "10 differ only by logging and
renames" understates `AbstractLdapConfiguration` (required flags, allowedValues trim) and `LdapConstants`
(deleted map) — a cherry-pick resolved toward upstream would put dead strategies back in the dropdown.

## Skeptic pass

I re-read every standing blocker and major and tried to talk myself out of each. What changed:

**Overturned — 07's clean verdict on `formatLdapMessage`.** Unit 07 recorded it as verified-clean per
the prior review ("the Apache codec always sets at least `""`"). Unit 12 reports it NPEs on a null
diagnostic. The tiebreaker is d63a42b itself: its null-guard on `indicatesPasswordConstraint` exists
because an NPE from a null diagnostic *actually happened* on eDirectory — which is incompatible with
"the codec always sets `""`". I side with 12; #7 above is the result, and 07's "Verified clean" entry
should not be relied on.

**Merged, not dropped — unit 01's two "new" blockers.** `:2165` and `:1065` were reported by unit 01
as new because the old *unit* list had lacked them, but they are prior summary #2 and #4. Counted once,
as still-open prior blockers. Same for the ErrorHandler misclassifications and the create()-leak item
(prior theme entries, now with unit-report line numbers).

**Dropped as a finding — "root DSE drops a connection" (prior #5's ConnectionManager half).** Unit 04
established that for *pooled* connections nothing is dropped — the connection stays owned by its
`ServerDefinition` regardless of the fetch outcome. The real, narrower defect is the runAs special
connection (leak + `IllegalStateException` on the reconnect path), folded into #3 and the cross-use
theme.

**Kept after failing to dismiss — #1 (TLS).** The only defence would be some other component setting
endpoint identification: the case-insensitive grep across the entire api-all 2.1.7 sources returns zero
hits, MINA 2.2.9's field defaults to null and is set by nothing in this stack, and the JDK gate at
`X509TrustManagerImpl.java:291` is the only identity check — dead code here. No system property enables
it globally. Survives as the top finding.

**Kept — #2.** The defence would be that the error handler runs before `next()` returns false; the
prior skeptic disassembled `SearchCursorImpl.next()` and this round re-verified the call site — nothing
consults the done message's result code on this path.

**Kept — #3, #5, #6.** All three were kept by the prior skeptic against the same defences (retry
churn, "INFO is off in production", pooling); the code is byte-unchanged since, and the re-reads
confirmed the exact orderings (`setConnection` at :444 after the bind; the modify path's hazard comment
proving the create path missed its guard).

**Kept — #8, with an honest scope note.** It needs a server returning an empty page with a live cookie,
or a referral page — legal but not routine; that is why it stays major despite reconciliation-deletes-
accounts consequences. The new referral-page variant is more reachable on eDirectory (referrals are
routine) but requires the search base to live in a non-local partition.

**Kept — #10, with reachability stated.** An empty REPLACE on `__ENABLE__` arises when midPoint sends a
clear-flag activation delta with no value. The bytecode verification removes the "getSingleReplaceValue
can't return null here" defence. If midPoint never emits that delta shape, the bug is latent — the fix
is one `Objects.requireNonNullElse` argument away regardless.

**Severity confirmed, not raised — #7 (NPE).** It converts every classified failure into an internal
error midPoint treats as a connector bug — worse UX than most majors — but the operation is still
reported as failed (nothing is silently misreported), so it stays major.

## Coverage

Checked and found clean this round, recorded so it is not re-derived: the ConnId threading model
(re-verified: no `StatefulConfiguration` anywhere; detector's MINA-thread read adjudicated with
reasoning); filter escaping (not re-derived per prior verdict); SPR offset-trim and VLV afterCount
arithmetic; VLV BUSY reconnect; `maximumNumberOfAttempts` liveness (retry `continue` paths live; only
the four `ReconnectException` branches dead); `searchByDn`'s UnknownUid-swallow (by design, unlike
`searchSingleEntry`); bind-failure flattening to `ConnectionFailedException` (deliberate, stops
misreading password changes as policy violations); `connect()` failure path (api-all disassembly:
single success return, disposes and rethrows — the missing close is dead code); selection arithmetic
and duplicate-primary detection; `dispose()`/close chains; `SystemSchemaLoader` streams; dead code
inventory (`getRandomConnection`, `brutalSearch`, `setExplicitConnection`, `SyncStrategy.fetchEntry*`,
`getUidValue`, `containsFilter` family — none reachable); static state (none mutable after clinit);
GuardedStringValue safety under current ConnId (with the recorded latent hazard if a future ConnId adds
a cleartext `toString()`); purge safety end to end; pom secrets and bundle identity (manifest verified
from the built jar); all 72 `@ConfigurationProperty` accessors have display/help keys in the catalogue
ConnId actually loads; the rig docs verified statement-by-statement against the scripts; git history
re-swept — no credentials added since `fd4d1c4`.

No static analysis is configured and none was installed; `mvn dependency:analyze` reports only the two
benign test-scope items it reported last time.

Leads left open deliberately: `ModifyTimestampSyncStrategy.java:160` sends the scan-start token with
every delta — if midPoint persists per-delta tokens, a crash mid-scan skips the undelivered remainder;
needs verification against midPoint's token persistence before being raised. `GuardedStringValue`'s
safety is one future-ConnId-`toString()` away from failing; worth a hardening guard, not a finding.
