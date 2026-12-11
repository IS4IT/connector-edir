# 07 — Util & logging

Scope: `src/main/java/com/evolveum/polygon/connector/ldap/LdapUtil.java` (~675 lines),
`ConnectionLog.java` (~187 lines), `OperationLog.java` (~96 lines). The old unit 07 also covered
`ErrorHandler`, `ConnectorBinaryAttributeDetector`, `ReconnectException` and `package-info`; those
findings are **not** dispositioned here — they belong to the error-handling / other units of this
review round.

Fork classification (against `refs/remotes/upstream/master`):

- `LdapUtil.java` — DIFFERS by exactly one line: `LdapConfiguration.PSEUDO_ATTRIBUTE_DN_NAME` →
  `AbstractLdapConfiguration.PSEUDO_ATTRIBUTE_DN_NAME` (line 72), the known fork rename.
  Everything else is upstream verbatim → all findings **[upstream]**.
- `ConnectionLog.java` — byte-identical → all findings **[upstream]**.
- `OperationLog.java` — DIFFERS by 37 added javadoc/inline comment lines, zero behavioural change
  → all findings **[upstream]**.

Decisive fact for the disposition below: `git log fd4d1c4..HEAD` (the 16 commits after the review
snapshot) touched **none** of these three files. There are no fix commits to cite; every status is
established against current source lines, which in all cases coincide with the old review's line
numbers.

## Prior findings — disposition

| prior finding (old loc) | status | evidence |
|---|---|---|
| blocker — `closeDoneCursor` throws `ConnectorException` *before* `cursor.close()`, so a not-DONE cursor leaks with no ABANDON and the throw masks the real exception from two `finally` blocks (`LdapUtil.java:444`) | **STILL OPEN** | `LdapUtil.java:444-445` — `if (!cursor.isDone()) throw ...` precedes `cursor.close()` at `:448`; no commit touched the file since `fd4d1c4`. Masking re-confirmed at both call sites: `AbstractLdapConnector.java:2185-2189` — on a `cursor.next()` failure (e.g. search timeout) the not-done cursor makes `:2187` throw a fresh `ConnectorException` that *replaces* the in-flight one (the retryable `ConnectorIOException`/referral classification is lost), *and* `returnConnection` at `:2189` is never reached, so the pooled connection leaks on top of the cursor leak; `SimplePagedResultsSearchStrategy.java:316-322` — the `CursorException` catch at `:316-317` deliberately swallows with `LOG.warn`, then the `finally` at `:321` throws over the swallow, turning a fully delivered paged import into a reported failure and contradicting the method's "errors … ignored" javadoc. Fix belongs here: close unconditionally (as `closeAbandonCursor` already does), then complain or downgrade the not-DONE case to `LOG.warn` |
| blocker — `OperationLog` applies no redaction and the add path logs the whole `Entry` after `processEntryBeforeCreate` has decrypted the password (`OperationLog.java:53` / `AbstractLdapConnector.java:1065`) | **STILL OPEN** | `AbstractLdapConnector.java:1057` calls `processEntryBeforeCreate` (method at `:1856-1874`, replaces `GuardedStringValue` with cleartext), then `:1065` `OperationLog.logOperationReq(connection, "Add REQ Entry:\n{0}", entry)` dumps the entry at INFO. The modify path proves the authors knew the hazard — `AbstractLdapConnector.java:1677`: *"processModificationsBeforeUpdate must happen after logging. Otherwise passwords might be logged."* — create has no such ordering guard |
| major — every `ConnectionLog.error*` method gates on `isError()` then emits via `LOG.info()`, so at logger level ERROR (and WARN) the record is dropped (`ConnectionLog.java:68`) | **STILL OPEN** | 14 emit sites, unchanged: `ConnectionLog.java:68, 73, 78, 83, 88, 93, 98, 103, 108, 114, 116, 122, 151, 185` all `if (!isError()) return; LOG.info(...)`. ConnId's `Log.info()` re-checks the level internally, so bind/add/modify/delete/search/schema failures leave no trace exactly when an operator raises the level to watch for them |
| major — `searchError`'s MessageFormat indexes shifted: `{1}` (the exception text) never rendered, base printed in the error slot, `{6}` (numEntries) printed twice (`ConnectionLog.java:151`) | **STILL OPEN** | `ConnectionLog.java:151-153` — format `"CONN {0} search error: {2} ({3} {4} {5}{6}): {6} entries returned"` against args `0=conn, 1=exception.getMessage(), 2=base, 3=scope, 4=filter, 5=tag, 6=numEntries`. Fix: renumber to `{1}..{6}`. **Named trap (from the prior skeptic, verified today):** `SyncStrategy.java:170-171` reuses `{1}` — `"Search for {0} in {1} (scope {2}) returned more than one entry:\n{1}"` with `{3}` = the full duplicate `Entry` never rendered. It *looks* like the same index bug but leaks nothing today; renumbering *that* one to print `{3}` would create a default-on (ERROR-level) full-entry dump. Drop the argument there, do not renumber it |
| major — `isObjectClass` iterates `entry.get(OBJECT_CLASS_AT)` without a null check → NPE aborts the whole sync run (`LdapUtil.java:350`) | **STILL OPEN** | `LdapUtil.java:350-352`, no null check; live path unchanged via `SyncStrategy.isAcceptableForSynchronization` → `SyncStrategy.java:96`; an entry whose `objectClass` is ACL-hidden makes the NPE abort `isAcceptableForSynchronization` and the sync run instead of skipping one entry |
| minor — inverted null branches in all three `logOperationError` overloads (`LdapUtil.java:278`) | **STILL OPEN** | `LdapUtil.java:278, 294, 314` — the 3-placeholder format is used when `additionalErrorMessage != null` (extra context dropped) and the 4-placeholder format when it is `null` (every line ends in a literal `null`). Concrete today: `ErrorHandler.java:102` always passes a non-null message (context dropped on every LDAP exception); `ErrorHandler.java:174` passes `null` (trailing `null` on every LDAP result error) |
| minor — `OperationLog` has no `Throwable` overload, stack traces discarded at seven call sites (`OperationLog.java:70`) | **STILL OPEN** | No overload added; all seven sites still pass `e` as a trailing vararg MessageFormat drops: `SearchStrategy.java:220`, `ModifyTimestampSyncStrategy.java:140`, `:175`, `AbstractLdapConnector.java:1073`, `:1290`, `:1695`, `:2023` (placeholder counts re-checked against args at each) |
| minor — `hexToBinary` validates nothing: odd length → `StringIndexOutOfBoundsException`, non-hex char → silent wrong bytes (`LdapUtil.java:372`) | **STILL OPEN** | `LdapUtil.java:372-380` unchanged; hot path unchanged — `AbstractSchemaTranslator.java:943` (`toLdapIdentifierValue` for binary-syntax UIDs) runs it on every lookup, and eDirectory defaults `uidAttribute` to the binary `GUID` |
| minor — `getUidValue` has no callers and NPEs when the uid attribute is absent (`LdapUtil.java:271`) | **STILL OPEN** | Still zero callers in `src/main` and `src/test` (only hits are `Uid.getUidValue()`, unrelated); NPE still reachable at `LdapUtil.java:271→273` the day anyone picks it up |

Counts: **0 FIXED, 9 STILL OPEN, 0 WRONG.**

## New findings

- `minor | src/main/java/com/evolveum/polygon/connector/ldap/LdapUtil.java:552 | toShortString's SortRequest branch appends "),” inside the per-key loop, so a multi-key sort control is logged as the garbled "Sort(cn:mr:A),sn:mr2:D)," (a closing paren and comma after every key, one opening paren); a null matchingRuleId also renders as "cn:null:A" | Move the ")," append out of the loop and close once after it; render a null matchingRuleId as "-"`. Reachable in this fork: `VlvSearchStrategy` builds `SortRequest` from the (comma-list-capable) `vlvSortAttribute` config (`VlvSearchStrategy.java:98`), and the description is produced for every logged VLV search (`LdapUtil.java:540-553`, consumed via `toShortString(req.getControls())` in `SearchStrategy.logSearchRequest`). Diagnostics-only damage; hence minor.

Everything else hunted for came up empty or dead — see below. The fresh-read surface is small:
these three files are upstream code already swept by a 14-report review, and the only fork-local
edits are a rename and comments.

## Verified clean

- DN suffix/RDN/AVA comparison (`isDescendantOf`/`equalsRdn`/`equalAva`) — verified clean in the
  prior review; not re-derived.
- `formatLdapMessage`/`sanitizeString` null-safety — confirmed per prior review: every live caller
  passes a server-produced `LdapResult` (`SimplePagedResultsSearchStrategy.java:187, :313`,
  `DefaultSearchStrategy.java:153`, `VlvSearchStrategy.java:287`, `ErrorHandler.java:118-171`), the
  Apache codec always sets at least `""` as diagnostic message, and `ResultCodeEnum.getMessage()` is
  a constant.
- MessageFormat placeholder-vs-argument counts at **every** other method of `ConnectionLog` and
  every call site of `OperationLog` — all correct except `searchError` (above): `success` ×4,
  `error` ×8, `errorTagged` ×3, `searchSuccess`, `searchWarning`, `searchReferral`,
  `failedCheckAlive`, `schemaSuccess`, `schemaError`; `SearchStrategy.java:193, :200, :215, :231`,
  `ModifyTimestampSyncStrategy.java:118, :146`, `AbstractLdapConnector.java:1065, :1079, :1280,
  :1285, :1670, :1685, :2000, :2012, :2123, :2144`.
- `OperationLog.logOperationErr` is the one logging façade that gets gating right: `isError()` guard
  → `LOG.error` emit, levels consistent (contrast `ConnectionLog` above).
- `formatConnectionInfo` (`LdapUtil.java:397-418`) has no null check, but every live path that can
  see a null connection guards first: `ConnectionLog.getConnectionDesc:160-176` (returns "-"),
  `ServerConnectionPool.isUnbindNeeded:358-360`; and `ConnectionManager.getConnection:126-153`
  throws `ConfigurationException` (`:131`) rather than returning null, so the `OperationLog` call
  sites always receive a live connection. Latent, not a finding.
- `hasModifierName` (`LdapUtil.java:382-395`) null-safe on the missing `modifiersName` attribute.
- `toWindowsTime` (live, used at `AbstractSchemaTranslator.java:805, :813`) and the
  `WINDOWS_EPOCH_OFFSET` arithmetic are correct; no overflow in any realistic range.
- `closeAbandonCursor`/`closeCursor` swallow-and-log exactly as documented.
- `sanitizeString`'s `\p{C}` scrub is also applied to exception messages in the
  `logOperationError(LdapOperationException)` overload (`LdapUtil.java:292`) — non-printable chars
  from eDirectory diagnostics cannot corrupt the log line.
- Dead code with **no callers** anywhere (fork deletions orphaned them; no failure mode, listed so
  nobody re-derives): `getIntegerAttribute` (`LdapUtil.java:92`, latent raw `NumberFormatException`),
  `containsFilter`/`containsObjectClassFilter` (`:235`, `:250` — their OrNode/NotNode blindness is
  moot), `windowsTimeToZonedDateTime` (`:167`), `anyValueContainsSubstring` (`:664`).
- `ConnectionLog` leaks no credentials: host/port, base, scope, filter, DN, entry counts only — no
  bind DN, no password, no attribute values (`getConnectionDesc` output only).
- `failedCheckAlive` (`ConnectionLog.java:156-158`) is ungated, but ConnId's `Log` re-checks the
  level inside `info()`, so it cannot emit when disabled — inconsistent, not broken.

## Notes for cross-cutting passes

- **Third `closeDoneCursor` call site** not in the prior record: `SyncStrategy.java:177`, not in a
  `finally` — when `cursor.next()` throws and the catches at `:178-182` fire, the close is skipped
  entirely, leaking the cursor with no ABANDON on the sync path. No masking there (nothing is
  swallowed into it), but the leak-on-throw defect in `closeDoneCursor` applies; unit 06 owns the
  call site, unit 07 the helper.
- **Suspected cross-thread state (per the single-threading note, recorded here only):**
  `LdapUtil.rnd` (`LdapUtil.java:67`) is static mutable state shared by all pooled connector
  instances and threads (used by `selectRandomItem` → `ServerConnectionPool.java:306`,
  `ConnectionManager.java:223`). `java.util.Random` is thread-safe (CAS on the seed), so no
  corruption — contention only. Benign, but it is the second shared-state surface besides
  `ConnectorBinaryAttributeDetector`.
- **OperationLog pass-through consequence beyond the add-path blocker:** whole-entry INFO dumps also
  exist on search paths — `SearchStrategy.java:200`, `AbstractLdapConnector.java:2144`,
  `ModifyTimestampSyncStrategy.java:146` — so any password attribute that ever enters
  `attributesToGet` would land in the log unredacted. Call sites owned by units 05/06; the
  redaction-capability gap is owned here.
- **Masking detail for the resource-lifecycle unit:** the `AbstractLdapConnector.java:2187` throw
  does not only mask the exception — it also skips `returnConnection` at `:2189`, adding a pooled
  connection leak to the cursor leak on every `resolveDn`-path failure (update/rename/delete,
  default binary `GUID` uid).
- **Trap cross-reference for whoever batches the MessageFormat fixes:** fix `ConnectionLog.searchError:151`
  by renumbering; fix `SyncStrategy.java:170` by *deleting* the fourth argument. They are not the
  same bug, and treating them alike creates a default-on entry dump (see disposition table).
- No commit between `fd4d1c4` and `HEAD` touched any of these three files, so the old review's line
  numbers remain valid verbatim; statuses above cite current lines only because the files are
  unchanged, not because fixes were re-verified into new locations.
