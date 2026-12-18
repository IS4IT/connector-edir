# 01 — Core connector

Scope: `AbstractLdapConnector.java` (2,244 lines, the whole ConnId SPI surface), `ErrorHandler.java`,
`ReconnectException.java`, `package-info.java`. Fork classification: `AbstractLdapConnector` DIFFERS from
`refs/remotes/upstream/master` (104+/48−: deleted sync-strategy arms, `DiscoverConfigurationOp` dropped from the
implements clause, `LdapConfiguration` → `AbstractLdapConfiguration`, added LOG statements — no logic changes);
`ErrorHandler`, `ReconnectException`, `package-info` are byte-identical ([upstream] verified per file).
`git log fd4d1c4..HEAD` shows **no commit touched any of these four files**, so every prior finding survives
unchanged or not at all.

## Prior findings — disposition

| prior finding (old loc) | status | evidence (commit hash / current loc) |
|---|---|---|
| `major` :1167 `saturateReferenceAttributeValues` NPE chain on `getAttributeByName(Name.NAME).getValue().get(0)` | STILL OPEN | AbstractLdapConnector.java:1167-1168; no commit touched the file since fd4d1c4 |
| `major` :1466 `getObjectReferenceAttribute` consults only `getSubjectAssociationSets()`; NPE at `associationHolders.stream()` when the object class is the object side (or case differs), null return → `setName(null)` | STILL OPEN | :1466 (get), :1468 (stream), :1417 (`attributeDeltaBuilder.setName(objectReferenceAttribute)`) |
| `minor` :1400 case-sensitive map `get` after case-insensitive loop match → `holder == null` NPE | STILL OPEN | :1400 (update path), :971-972 (create path), map built as plain `HashMap` at :1632 |
| `minor` :868 `options.getPagedResultsOffset()` dereferenced without the `options != null` guard in the AUTO branch | STILL OPEN | :868 unguarded; contrast the guard at :834, `getScope` :808, `getBaseDn` :791 |
| `minor` :1163 non-reference values silently skipped (no `else`) → membership delta with plain strings produces zero modifications, `updateDelta` returns success | STILL OPEN | :1165 `instanceof ConnectorObjectReference`, no else branch |
| `minor` :147 `testPartialConfiguration`/`discoverConfiguration` dead behind `//@Override` (wizard discovery and partial test silently do nothing) | STILL OPEN (known-open) — [fork] | :147 and :154 `//@Override`; the implements-clause drop is fork-local (verified in the upstream diff); `addServerSpecificConfigurationSuggestions` :178 remains unreachable from the framework |
| `minor` :1933 cached `syncStrategy` pins the pre-`test()`/`schema()` `SchemaManager`/`AbstractSchemaTranslator`; `dispose()` leaves it holding a closed manager | STILL OPEN | `chooseSyncStrategy` :1933-1948 caches; `cleanupBeforeTest` :215-218, `schema()` :482-483 and `dispose()` :2216-2218 null `schemaManager`/`schemaTranslator` but never `syncStrategy` |
| `minor` :2120 `searchSingleEntry` retry loop only iterates on `ReconnectException`, which nothing constructs; exhaustion returns null → `UnknownUidException` | STILL OPEN (narrowed) — known-open | `grep -rn "new ReconnectException" src/` → no hits; `instanceof` at :2177, exhaustion falls out at :2192 with `entry == null` → `resolveDn` :2064 reports UnknownUid. Narrowed per the 99-summary skeptic pass: the broader "maximumNumberOfAttempts has no effect anywhere" claim was dropped — the strategies have live retry `continue` paths; only the four `instanceof ReconnectException` branches and this loop's iteration are dead |

Carried known-open (confirmed, belongs to the sync unit's file): live sync can never emit DELETE —
`ModifyTimestampSyncStrategy.java:155` hardcodes `SyncDeltaType.CREATE_OR_UPDATE`.

## New findings

### Blocker

- `blocker | src/main/java/com/evolveum/polygon/connector/ldap/AbstractLdapConnector.java:2165 | any non-SUCCESS single-entry search (insufficientAccessRights, busy, timeLimitExceeded) is read as "entry not there": `cursor.next()` returns false on a done message regardless of result code (verified against the API jar in the prior skeptic pass), so `return null` → `resolveDn` :2064 throws `UnknownUidException` → midPoint marks the shadow dead and reconciliation deletes/recreates the account; same root cause makes create()'s read-after-create throw `UnknownUidException` for the entry it just committed (:1122) | read the `SearchResultDone` result code before treating the cursor as empty and run non-SUCCESS codes through `processLdapResult` [upstream] (= 99-summary #2; not in the old unit list, so recorded here)`

- `blocker | src/main/java/com/evolveum/polygon/connector/ldap/AbstractLdapConnector.java:1065 | the new account's password is logged in cleartext at INFO: `processEntryBeforeCreate` decrypts the entry at :1057, then the whole decrypted `Entry` is logged at :1065 via `OperationLog.logOperationReq` (gated only on `LOG.isInfo()`, OperationLog.java:66) — the modify path guards exactly this with an explicit comment and ordering (:1678), create does not | move `processEntryBeforeCreate` after the Add-REQ log, or log a masked dump of the entry [upstream] (= 99-summary #4; not in the old unit list, so recorded here)`

### Major

- `major | src/main/java/com/evolveum/polygon/connector/ldap/AbstractLdapConnector.java:1108 | in create() the connection borrowed at :1063 is leaked when `resolveDn` (:1108) or `updateAssociationsAttempt` (:1109) throws — `returnConnection` at :1112 is skipped — and the already-committed entry is reported to midPoint as a failed create, so the inevitable retry collides with `AlreadyExists`; a real socket/TLS leak under `runAsStrategy=bind` (config still present, AbstractLdapConfiguration.java:489) | wrap the association block in try/finally or return the connection before the association updates [upstream] (confirms the 99-summary theme item "create() has five release points and misses the association path")`

- `major | src/main/java/com/evolveum/polygon/connector/ldap/ErrorHandler.java:154 | `SIZE_LIMIT_EXCEEDED`/`TIME_LIMIT_EXCEEDED` → `PermissionDeniedException` (and `LdapAdminLimitExceededException` → `ConnectorSecurityException` at :45) — a routine eDirectory server-limit hit during search/update is reported to midPoint as an access-rights or credentials problem, sending admins to chase ACLs and aborting reconciliation | map the limit codes to `ConnectorIOException` (or handle as partial results) [upstream]`

- `major | src/main/java/com/evolveum/polygon/connector/ldap/ErrorHandler.java:147 | `OTHER` — the generic catch-all server result code — maps to `ConfigurationException`, so a transient eDirectory internal error puts the resource into midPoint's configuration-error state | map to `ConnectorException`/`ConnectorIOException` [upstream]`

### Minor

- `minor | src/main/java/com/evolveum/polygon/connector/ldap/AbstractLdapConnector.java:339 | `initializeSchemaManager` borrows a connection and never returns it — no `finally`; every schema-load failure (throws at :386, :397, :410, :412, :416) leaks it outright, and even success abandons it | return the connection in a finally after loading [upstream]`

- `minor | src/main/java/com/evolveum/polygon/connector/ldap/AbstractLdapConnector.java:1434 | the objectClassViolation recovery matches the hard-coded text `object class 'X' requires attribute 'Y' (65)` — OpenLDAP's diagnostic phrasing; eDirectory's diagnostic differs, so the dummy-member fallback never fires on the only server this fork targets and the original exception is rethrown at :1450 | classify on the LDAP result code (e.g. a dedicated exception for OBJECT_CLASS_VIOLATION) instead of message text [upstream]`

- `minor | src/main/java/com/evolveum/polygon/connector/ldap/AbstractLdapConnector.java:1025 | create() dereferences `ldapAttributeType.getName()` with none of the null handling `addAttributeModification` applies at :1719-1723 — with `managedAssociationPairs` set, a virtual association attribute (`isVirtualAttribute` → `toLdapAttribute` returns null) that is not a holder name (so not caught at :969-1011) kills create() with a bare NPE | apply the same null check/exception as the update path [upstream]`

- `minor | src/main/java/com/evolveum/polygon/connector/ldap/AbstractLdapConnector.java:1080 | `connectionLog.success` is written before the result code is checked (add :1080, modify :1687), and `deleteAttempt`'s LdapException catch (:2022-2024) records no connectionLog entry at all — the connection log reports failed add/modify as successes and omits failed deletes from the audit trail | move success logging behind the SUCCESS check; add `connectionLog.error` in the delete catch [upstream]`

- `minor | src/main/java/com/evolveum/polygon/connector/ldap/AbstractLdapConnector.java:1236 | copy-pasted hint-fallback WARN says "Attempt to delete object with DN failed" on the updateDelta (:1236) and rename (:1263) paths, directing whoever debugs a failed update/rename to deletes | use a per-operation message [upstream]`

## Verified clean

- `executeQuery` dispatch (by DN / by UID / secondary-identifier OR / usual) and the `SearchResult` reporting incl. the null-strategy "found nothing" path (:581-597); the MID-7091 cursor-drain workaround in `searchSingleEntry` (:2147-2160) is correct, including the abandon-on-second-result branch.
- GuardedString handling on the **modify** path: masked `dumpModifications` is logged before decryption and `processModificationsBeforeUpdate` runs after logging (:1669-1681), with the hazard comment at :1678; `dumpModifications` masks the configured password attribute (:1885-1886) and renders binary values by length only.
- GuardedString.toString / entry logging before create-decryption is safe (:1053-1055) — the leak is only the post-decryption log at :1065 (reported above).
- `deleteAttempt` result-code handling and log ordering (:2015-2020) are correct, unlike add/modify (reported above).
- `resolveDn` DN-uid fast path, faux-attribute fallback under `allowUnknownAttributes` (:2047-2057), and the UnknownUidException on genuine not-found (:2063-2065).
- `getBaseDn`/`getScope` null-safety for `options` (:791-819) — the only unguarded dereference is the AUTO-branch one already on file (prior #4).
- `chooseSearchStrategy` control-support checks, allowPartialResults shortcut, and the none/spr/vlv/auto branches.
- `searchBySecondaryIdentifiers` dedupe-by-uid inner handler (:697-711) and swallow-of-UnknownUid on the DN leg (:718-721).
- `isUsePermissiveModify`/`isUseTreeDelete` caching and unknown-value validation (:491-533); `applyAdditionalSearchFilterNode` AND-composition and null handling (:2233-2243).
- Sync dispatch: AUTO falls back to modifyTimestamp (correct after the fork's deletions), NONE throws UnsupportedOperationException, unknown values rejected (:1933-1957).
- Update-delta rename flow: `__NAME__` delta consumed by `ldapRename` and skipped in `ldapUpdateAttempt` (:1212-1221, :1312-1314); DN-uid sideEffects construction (:1377-1391).
- ErrorHandler: the rest of both tables is internally consistent — `LdapNoSuchObjectException`/`NO_SUCH_OBJECT` → UnknownUid (correctly swallowed as empty by `searchByDn`), `ENTRY_ALREADY_EXISTS`/`CONSTRAINT_VIOLATION` → AlreadyExists, `LdapNoPermissionException` → PermissionDenied, connection family → ConnectionFailed/ConnectorIOException, non-printable-char sanitisation.
- `dispose()` ordering (close manager before nulling), `ReconnectException` and `package-info` are trivially clean.

## Notes for cross-cutting passes

- `ErrorHandler.processLdapException` passes `connectorMessage` twice into `LdapUtil.logOperationError` (:102) and `processLdapResult` passes `null` (:174); combined with LdapUtil's inverted null branches (99-summary, LdapUtil.java:278) some error records lose the diagnostic or print literal "null" — adjudicate together with the LdapUtil unit, not here.
- Latent (dead today): if the `ReconnectException` branch in `searchSingleEntry` were revived, `finally` returns the freshly `reconnect()`-ed connection (:2178 + :2189) and the loop then reuses it — flag when anyone touches reconnect.
