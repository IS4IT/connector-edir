# 12 — Error handling (cross-cutting)

## Method

Whole-repo pass over `src/main/java`, focused on the path from throw site to what midPoint finally
sees. Every `catch` block in the tree was located (`grep -n 'catch'`, 121 hits across 15 files) and
read in context; every site that checks, ignores, or converts an LDAP result code was traced to the
ConnId exception type it produces. The seven prior findings listed in the task were re-verified
line by line, and the additional error-path findings from `fd4d1c4:docs/review/04`, `06` and `12` were
re-checked in the same sweep. midPoint-side consequences are stated for each finding: exception
type, message, and whether shadow/resource state stays consistent.

The decisive structural fact: `git diff fd4d1c4..HEAD --stat -- src/main/java` shows exactly four
changed files — `AbstractLdapConfiguration` (sync-strategy list), `EDirectoryLdapConnector`
(d63a42b, the one error-path fix), `EDirectoryLdapFilterTranslator`, `EDirectorySchemaTranslator`.
**Every other file containing error handling is byte-identical to the snapshot the prior review
examined**, so prior findings in them are open by construction; each was still re-read rather than
assumed.

The prior review's central verdict was: *"on error the code tends to leak the resource, mask the
original exception, and report the operation as something other than what happened."* After d63a42b
and the 15 other post-review commits, that verdict still stands essentially unchanged. d63a42b
fixed one cluster — misleading and crashing diagnostics in the eDirectory result-processing block —
but none of the three structural behaviors: the bind-failure leak, the `closeDoneCursor` masking
and the new NPE-masking (below) are open, and `searchSingleEntry` still converts every non-SUCCESS
result into "entry not there".

## Prior findings — current status

The task's seven items first, then the remaining prior error-path findings.

1. **Any non-SUCCESS `SearchResultDone` read as "entry not there" — STILL OPEN (blocker).**
   `AbstractLdapConnector.java:2163-2165`: `cursor.next()` returning `false` (which the Directory
   API does for *every* done message, whatever the result code) still falls into
   `// Entry is not there. return null;`. `resolveDn` (`:2063-2064`) still throws
   `UnknownUidException` on that null, on the path of every update, rename and delete (uidAttribute
   is GUID by default). midPoint marks the shadow dead and reconciliation re-creates the account
   for a transient `insufficientAccessRights`/`busy`/`unavailable`. The read-after-create twin is
   also unchanged: `AbstractLdapConnector.java:1119-1122` still throws
   `UnknownUidException("Cannot re-reading entry to get UID, entry was not found")` for an entry the
   `add` at `:1070` just committed, so a create that succeeded is reported as not-found.
   Fix (unchanged from prior report): after `next()` returns `false`, inspect
   `cursor.getSearchResultDone()`; anything other than `SUCCESS`/`NO_SUCH_OBJECT` must go through
   `processLdapResult`, and a failed read-after-create must report "created but could not re-read".

2. **ErrorHandler misclassification — STILL OPEN.**
   `ErrorHandler.java:152-156`: `SIZE_LIMIT_EXCEEDED` and `TIME_LIMIT_EXCEEDED` still map to
   `PermissionDeniedException`. A search hitting eDirectory's server-side time limit tells midPoint
   the connector was denied access — an authorization incident instead of a tunable limit.
   `ErrorHandler.java:147-149`: `OTHER` and `LOOP_DETECT` still map to `ConfigurationException`;
   eDirectory returns result code 80 (`other`) for several internal/NMAS conditions, and midPoint
   reads that as "resource misconfigured", sending the operator chasing configuration while the
   directory was answering with a routine server-side condition. File identical to upstream.

3. **Success logged before the result code is checked — STILL OPEN.**
   `AbstractLdapConnector.java:1080` writes `connectionLog.success(connection, "add", ...)` before
   the `SUCCESS` check at `:1084`; `:1687` does the same for `modify` before the check at `:1689`
   — the connection log records "add/modify success" for operations that failed (delete, in
   contrast, is correctly ordered: error at `:2016`, success at `:2020`).
   `SearchStrategy.java:204-210` still calls `connectionLog.searchSuccess(...)` for any non-null
   `SearchResultDone`, including `REFERRAL` and `INSUFFICIENT_ACCESS_RIGHTS` — the connection log,
   the operator's per-operation record, reports "search success: N entries returned" for searches
   the server rejected.

4. **`processCreateResult` logging "created successfully" on the failure path — FIXED (d63a42b).**
   Both `processCreateResult` (`EDirectoryLdapConnector.java:180`) and `processModifyResult`
   (`:215`) now log "Add/Modify of LDAP entry … failed, result code: …". The same commit fixed the
   NPE on a null diagnostic message in the password-constraint match (null-safe
   `indicatesPasswordConstraint`, `:190-192`), the case-sensitive `"password"` match, and the
   decrypted `dumpModifications` content in the exception message (now attribute names only,
   `:212-213`) — see "Verified clean". The sibling NPE in the *generic* error path was not fixed
   and is reported below as a new finding.

5. **`catch (Throwable)` sites — STILL OPEN (all three).**
   `AbstractLdapConnector.java:1235` (`updateDelta`, hint-DN attempt), `:1262` (`ldapRename`) and
   `:1975` (`delete`) still swallow *everything* — `OutOfMemoryError`,
   `PermissionDeniedException`, `InvalidAttributeValueException` — at WARN, then silently replay
   the operation against the resolved DN. On the update path the replay double-applies: the first
   `ldapUpdateAttempt` runs `updateAssociationsAttempt` (`:1358-1363`) *before* the main `modify`, so
   a late failure re-issues group-membership modifications already committed. On the delete path
   the replay calls `resolveDn`, which — via open finding 1 — turns a permission error into
   `UnknownUidException`, and midPoint marks a still-existing account as gone. All three sit behind
   `useUnsafeNameHint` (default `false`, `AbstractLdapConfiguration.java:423`), which scopes the
   blast radius but leaves the trap armed for exactly the deployments that enable the option.
   Fix: catch only stale-DN exceptions (`UnknownUidException`, `LdapNoSuchObjectException`) and
   rethrow everything else.

6. **Referral fall-through loop — STILL OPEN (blocker).**
   `DefaultSearchStrategy.java:145-148`: the `REFERRAL` branch still sets the unused `referral`
   local, logs "Ignoring referral", and has no `break`; control reaches the bottom of
   `OUTER: while (true)` and the identical search is re-sent. Every entry already delivered is
   handed to midPoint again on each of the 10 attempts (`maximumNumberOfAttempts`,
   `AbstractLdapConfiguration.java:199`) before `incrementRetryAttempts()`
   (`SearchStrategy.java:338-345`) throws `ConnectorIOException("Maximum number of attempts
   exceeded")` — discarding the last real LDAP error entirely. eDirectory returns result code 10
   routinely for base DNs in partitions the contacted replica does not hold.

7. **Empty page with live cookie reported complete — STILL OPEN (both strategies).**
   `SimplePagedResultsSearchStrategy.java:218-221` and `VlvSearchStrategy.java:329-331`: a page
   returning zero entries still `break`s out of the paging loop regardless of the cookie, leaving
   `completeResultSet=true`, so `executeQuery` hands midPoint a `SearchResult(..., true)` for a
   truncated set — reconciliation then treats every unfetched account as deleted.

Remaining prior error-path findings, all in files untouched since `fd4d1c4` and re-verified in
place (line numbers unchanged from the prior reports):

| prior finding | status |
|---|---|
| blocker: failed bind leaks socket/TLS/MINA thread — `closeServerConnection` runs while `serverDef.getConnection()` is still null (`ServerConnectionPool.java:434-443`); midPoint retries failed binds, so leaks accumulate | OPEN |
| major: runAs failed bind closes the *shared pooled* connection and leaks the runAs connection (`ServerConnectionPool.java:624-634`) | OPEN |
| major: `closeDoneCursor` throws *before* `cursor.close()`, masking the in-flight exception from `finally` — `AbstractLdapConnector.java:2186-2188`, `SimplePagedResultsSearchStrategy.java:321`, throw site `LdapUtil.java:444-446` | OPEN |
| major: `ReconnectException` never constructed; the four `instanceof` branches (`AbstractLdapConnector.java:2177`, `DefaultSearchStrategy.java:160`, `SimplePagedResultsSearchStrategy.java:193`, `VlvSearchStrategy.java:294`) are dead, and `searchSingleEntry`'s retry loop is effectively an `if` | OPEN |
| major: root DSE without `supportedControl` leaves the field null → `isControlSupported` NPEs (`ConnectionManager.java:397`, `:422-424`) | OPEN |
| major: `ConnectionLog` `error*` methods gate on `isError()` but emit via `LOG.info`, so at ERROR/WARN level every bind/add/modify/delete/search error leaves no trace (`ConnectionLog.java:67-68` and 10 sibling sites) | OPEN |
| major: `ModifyTimestampSyncStrategy` closes its `EntryCursor` on the happy path only — midPoint aborting a LiveSync run via a handler exception, or either catch firing, leaks cursor and connection (`ModifyTimestampSyncStrategy.java:171` vs `:139`, `:174`) | OPEN |
| minor: no `try/finally` around cursors in the three search strategies — a throwing midPoint handler abandons nothing and leaves the connection un-returned | OPEN |
| minor: `create()` returns the connection on five paths but misses the association-delta path — `updateAssociationsAttempt` at `AbstractLdapConnector.java:1108-1109` throws with the connection from `:1063` still held | OPEN |
| minor: `searchError` format indices shifted — `{1}` never printed, `{6}` twice; every logged search error is missing its reason (`ConnectionLog.java:151`) | OPEN |
| minor: `logOperationError` branches inverted in all three overloads — the additional message is never printed (`LdapUtil.java:278-281`, `:294-297`, `:314-317`) | OPEN |
| minor: association-update catch builds `InvalidAttributeValueException` without cause and `e.getMessage().contains(...)` NPEs on a null message (`AbstractLdapConnector.java:1452-1457`, `:1434`) | OPEN |
| minor: non-SUCCESS bind result rethrown without cause (`ServerConnectionPool.java:562`); trust-manager failure likewise, with the caught exception passed as a format arg instead of a throwable (`:458-461`) | OPEN |
| minor: `MessageDigest` failure drops the cause (`AbstractSchemaTranslator.java:2020-2021`) | OPEN |
| minor: `executeSearch` returns `null` after swallowing `LdapReferralException`; callers dereference it (`SearchStrategy.java:178-182` → `DefaultSearchStrategy.java:87`, SPR `:111`/`:302`, VLV `:154`) — latent, API 2.1.7 does not currently throw this synchronously | OPEN |

## New findings

major | src/main/java/com/evolveum/polygon/connector/ldap/LdapUtil.java:324 | `formatLdapMessage` calls `sanitizeString(ldapResult.getDiagnosticMessage())` and `sanitizeString` (`:327-329`) dereferences it unguarded — and the diagnostic message is optional in the protocol, with `LdapResultImpl` leaving it null (the very condition d63a42b's commit message documents as real). Every failed operation whose response carries no diagnostic text therefore throws a `NullPointerException` *instead of* the classified ConnId exception, on every result-code error path: create (`AbstractLdapConnector.java:1087` → `ErrorHandler.processLdapResult`), modify (`:1691`), delete (`:2017`), bind (`ServerConnectionPool.java:553`) and all three search strategies. Notably a `CONSTRAINT_VIOLATION` with no text now survives d63a42b's null-safe password check at `EDirectoryLdapConnector.java:175-176` only to NPE two frames later in the `AlreadyExistsException` construction — midPoint sees an internal NPE where it should get `AlreadyExistsException`/`PermissionDeniedException`/etc. and loses all policy handling for the case | null-guard `sanitizeString` (return "" for null) or default the diagnostic in `formatLdapMessage`; add a regression test with a diagnostic-less result

major | src/main/java/com/evolveum/polygon/connector/ldap/search/SimplePagedResultsSearchStrategy.java:180 | the SPR and VLV referral branches log "Ignoring referral" and fall out of the result-code chain into the `responseResultCount == 0` break (`SPR :218-221`, `VlvSearchStrategy.java:267-268` → `:329-331`), ending the search with `completeResultSet=true` — a paged search whose base lives in a non-local partition returns a referral page with zero entries, so midPoint receives "search complete, 0 (or N) entries" and reconciliation deletes or un-does every account in the referred partition; the prior review cited SPR/VLV's break as the fix shape for the `DefaultSearchStrategy` loop, but as written it is the same silent-truncation class as the empty-page finding | on `REFERRAL` call `setCompleteResultSet(false)` before breaking (or throw a named error), in both strategies

minor | src/main/java/com/evolveum/polygon/connector/ldap/AbstractLdapConnector.java:2171 | `searchSingleEntry` converts a `CursorLdapReferralException` into `ConfigurationException` ("Got referral to … Referrals are not supported any more") — a per-entry data/topology condition (entry in a non-local partition) during `resolveDn`, read-after-create or the poly-attribute pre-read is reported to midPoint as a resource configuration error, the class midPoint treats as "fix your resource setup", instead of a per-object failure | throw `ConnectorException` naming the object and referral, not `ConfigurationException`

minor | src/main/java/com/evolveum/polygon/connector/ldap/sync/ModifyTimestampSyncStrategy.java:174 | the sync search wraps *every* `LdapException` as `ConnectorIOException("Error searching for changes")`, bypassing `errorHandler` entirely — a `NO_SUCH_OBJECT` (base context removed), `LdapUnwillingToPerform` or authentication failure during live sync is reported as an I/O error, which midPoint classifies as transient and keeps retrying at every sync run without ever surfacing the real cause | route through `errorHandler.processLdapException` like every other search path

## Verified clean

- **d63a42b's actual scope.** The eDirectory result-processing block is now solid:
  `processCreateResult`/`processModifyResult` handle a null diagnostic (`indicatesPasswordConstraint`,
  `:190-192`), match case-insensitively, log failure as failure, and keep decrypted values out of the
  exception midPoint persists (`modifiedAttributeNames`, `:219-226`) while the full dump stays in the
  log. `processModifyResult(String, …, LdapException)` preserves the cause (`:243`).
- **delete()** logs `connectionLog.error` before throwing and `success` only after the result-code
  check (`AbstractLdapConnector.java:2015-2020`) — the one operation with correct ordering.
- **Bind-failure flattening to `ConnectionFailedException`** (`ServerConnectionPool.java:434-443`,
  `:538-548`) is deliberate and correct: it stops midPoint misreading a wrong service password
  during a password change as a policy violation. Only the missing cause at `:562` is deficient.
- **`connect()` failure path** (`ServerConnectionPool.java:492-508`) closes the connection and
  passes the cause — no leak, no masking.
- **`SyncStrategy.searchSingleEntry`** (lookup variant, `SyncStrategy.java:130-190`) routes through
  the error handler and fails loudly on multiple entries — no silent-null path.
- **Schema-init error paths** (`AbstractLdapConnector.java:383-417`): schema load errors throw
  `ConnectorIOException` with the error list, `ParseException` causes map to
  `InvalidAttributeValueException`, the generic catch preserves message and cause. No masking.
- **The three `catch (Exception)` blocks** outside those (`AbstractLdapConnector.java:426`,
  `ServerConnectionPool.java:496`, `:661`) wrap or log with cause; none swallows silently.
- **VLV `BUSY` handling** (`VlvSearchStrategy.java:273-284`) is bounded by `incrementRetryAttempts`
  and throws a named `ConnectorIOException` when reconnect fails.
- **`searchByDn`'s `UnknownUidException` → empty result** (`AbstractLdapConnector.java:634-639`) is
  by-design correct for a base-object search, unlike `searchSingleEntry`.
- **`checkAlive()` pretending OK** is deliberate and documented in-code; dispose/close chain was
  verified clean by the prior review and is unchanged.
- Known-open and documented rather than re-derived: reciprocal group membership has no compensation
  on partial failure (`EDirectoryLdapConnector.postUpdate` → `addGroupMemberShipModifications`,
  first failing member aborts the loop after the group's own `member` was committed); live sync
  hardcodes `CREATE_OR_UPDATE` and derives its token from the host clock (CLAUDE.md records both).
