# 13 — Concurrency & state (cross-cutting)

## Method

Whole-repo pass over `src/main/java` hunting for state that escapes the ConnId single-threaded
model: static mutable fields, instance fields written in one callback and read in another (with
special attention to the MINA I/O thread), caches shared across pooled connector instances,
unsynchronized lazy initialization, and per-operation mutation of pooled connections. The two
load-bearing facts were re-verified directly in this tree: (a) `AbstractLdapConfiguration.java:37`
declares only `extends AbstractConfiguration` — `StatefulConfiguration` appears nowhere under
`src/main/java`, so every pooled connector instance owns a private, `SerializerUtil.cloneObject`
copy of its configuration bean; (b) the `ConnectorBinaryAttributeDetector` is created once per
`ServerConnectionPool` (`ServerConnectionPool.java:68`) and registered on every connection's
`LdapConnectionConfig` at `ServerConnectionPool.java:421` (`connectionConfig.setBinaryAttributeDetector(...)`).
As established from the framework jars, `ConnectionManager` is per connector instance — created in
`init()` (`AbstractLdapConnector.java:127`), closed and nulled in `dispose()` (`:2210-2223`) — and
nothing static ever escapes it; pools, `ServerDefinition`s and connections cannot outlive or be
shared between instances. `git diff --stat fd4d1c4..HEAD -- src/main/java` shows only 4 changed
files (config, the three eDirectory files), so `AbstractLdapConnector`, `ServerConnectionPool`,
`ConnectionManager`, the search/sync strategies, `AbstractSchemaTranslator` and the detector are
byte-identical to the snapshot the prior review examined — prior findings in them are open by
construction, and each was still re-read rather than assumed.

## Prior findings — current status

1. **`getMemberOfAllowedValues()` live-array write-back — STILL OPEN, still NOT a concurrency
   defect (minor design smell).** `AbstractSchemaTranslator.java:1789-1796` (`shouldValueBeIncluded`)
   still calls `configuration.setMemberOfAllowedValues(...)` from the entry→ConnectorObject
   conversion path when the configured array is empty. Re-verified both halves of the prior
   verdict: the bean is private per instance (implements clause, item (a) above), and the
   derivation is idempotent — the write fires only when the array is empty, writes a value derived
   from `configuration.getBaseContext()` (fixed after `init()`), and an array-reference store is
   atomic, so even the theoretical shared-config case would write the same value. The
   "one interface declaration away from being false" caveat stands: adding `StatefulConfiguration`
   would make the bean shared across pooled instances — but even then the write is idempotent and
   constant, so the residual risk is a benign same-value race, not corruption. Report remains a
   minor design smell (a read path mutating the configuration object), not a defect.

2. **`syncStrategy` cache pins a discarded schema — STILL OPEN (minor, upstream-inherited).**
   First reported in `docs/review/01-core-connector.md:29` and re-verified still open in
   `docs/review-2026-09/01-core-connector.md:21`. From the concurrency angle this is the one
   per-instance derived-state cache that survives the deliberate schema reset:
   `chooseSyncStrategy()` (`AbstractLdapConnector.java:1933-1948`) lazily creates the strategy once
   and caches it in an instance field, while `SyncStrategy` stores `schemaManager` and
   `schemaTranslator` as `final` fields (`SyncStrategy.java:53-54`, captured at construction,
   `AbstractLdapConnector.java:1952`). `cleanupBeforeTest()` (`:215-218`) and `schema()` (`:482-483`)
   null the connector's `schemaManager`/`schemaTranslator` to force a fresh schema read, and the
   next operation re-creates them and re-points the pools and the detector — but never `syncStrategy`.
   Concrete cross-use interleaving: `init()` → first `sync()`/`getLatestSyncToken()` caches a
   strategy bound to translator T1/manager M1 → operator runs "Test connection" (`test()` →
   `cleanupBeforeTest()`) → midPoint re-reads the schema → any search/create now runs on the fresh
   T2/M2 (full re-fetch from the server) → every subsequent `sync()` still translates entries with
   T1/M1. `prepareConnIdSchema()` in the same `sync()` call even materializes T2, so one call uses
   two translators. Behaviour is identical while the server schema is unchanged — which is the
   normal case — but a schema extension deployed between the two snapshots is invisible to live
   sync (new attributes silently dropped from deltas, wrong value types) until the connector
   restarts. Fix: null `syncStrategy` in `cleanupBeforeTest()`, `schema()` and `dispose()` (the
   last one because it leaves the strategy holding a closed `ConnectionManager`).

3. **Failed bind leaks the fresh connection and the runAs variant tears down the pooled one —
   STILL OPEN.** Prior blocker #5, state-bookkeeping half, unchanged and re-confirmed:
   `connectServer` (`ServerConnectionPool.java:426-446`) calls
   `closeServerConnection(serverDef, "failed bind", e)` at `:435` on a fresh connection that was
   never stored — `serverDef.setConnection(connection)` happens only at `:444` after a successful
   bind — so the close act operates on the *old* (or absent) slot connection and the new one leaks
   socket, TLS session and MINA processor thread. The runAs twin at `:624-625`
   (`createSpecialConnectionBind`) additionally closes the shared pooled connection of that server
   (`serverDef.getConnection()`), so a wrong runAs password destroys a healthy pooled connection
   that the next non-runAs operation has to rebuild. `ServerDefinition.connection` is the only
   bookkeeping mechanism for connections; both paths let a connection escape it.

4. **runAs special connection on the reconnect path → `IllegalStateException` — STILL OPEN
   (minor).** Reported in `docs/review-2026-09/04-connection.md:42`; re-verified as a
   connection-bookkeeping (cross-use) issue rather than a thread issue: `findServerDefinition`
   (`ServerConnectionPool.java:216-226`) matches connections by slot identity, and special
   runAs-bind connections are never stored in a slot, so any mid-operation failure on them routed
   through `getConnectionReconnect` (`:278-281`) throws
   `IllegalStateException("No server for connection, probably a connector bug")` instead of
   reconnecting — concretely reachable on the opportunistic root-DSE bootstrap
   (`ConnectionManager.java:142`) on the first operation after `init()` when runAs credentials are
   supplied and the root-DSE read times out. The real failure (timeout) is masked and no failover
   is attempted. The same catch in `ConnectionManager.getConnection` (`:135-153`) that aborts on a
   plain `LdapException` never returns the special connection — the prior "drops a connection"
   resource item, still open, only a hard leak under `runAsStrategy=bind`.

## New findings

1. `minor | search/SimplePagedResultsSearchStrategy.java:114-122 (twin: search/VlvSearchStrategy.java:157-165) | a mid-search timeout replays connection A's RFC 2696 cookie on the fresh connection B, so the paged continuation either fails with an error result or restarts the search | reset `cookie = null` (and `setCompleteResultSet(false)`, or fail the search) in the `connectionReconnect` branch instead of `continue OUTER` with the stale cookie`

   Interleaving (cross-**use**, not cross-thread — the paged-search state belongs to one connection
   and is replayed on another): SPR is the paging strategy this connector suggests first
   (`EDirectoryLdapConnector.discoverConfiguration`, `:373-377`). midPage runs a paged
   reconciliation search; page 2's `searchCursor.next()` throws `LdapConnectionTimeOutException`
   (`SimplePagedResultsSearchStrategy.java:114`). The handler calls
   `connectionReconnect(baseDn, e)` (`SearchStrategy.java:278-284`), which obtains a brand-new
   connection (new socket, TLS session, fresh bind) and returns it via `incrementRetryAttempts()` →
   `continue OUTER` (`:120-122`). The next iteration rebuilds the request via
   `prepareSearchRequest`, which fills the PagedResults control with the unchanged instance field
   `cookie` — the server-chosen token minted on the now-dead connection. RFC 2696 makes cookie
   validity a server-side property; eDirectory does not carry a paged context across connections,
   so the request either fails (`unwillingToPerform`/`protocolError` → whole search aborts despite
   pages already delivered) or is treated as a cookie-less new search — re-delivering page 1 to the
   midPoint handler as duplicates inside the same `executeQuery`. The in-code TODO at `:197-199`
   flags exactly this shape ("Will the cookie be useful in a new connection?") — but only on the
   *dead* `ReconnectException` branch; the *live* timeout path at `:120-122` has the defect with no
   guard. VLV is identical with `contextId`: `VlvSearchStrategy.java:157-165` keeps `cookie`
   across `connectionReconnect` (only the `BUSY` branch at `:278-283` resets it — and that reset is
   the correct pattern for both).

## Verified clean

Checked and found clean, recorded so it is not re-derived:

- **No static mutable state anywhere.** All `static` members are `static final` constants, static
  final Loggers, or static methods. The two static collections — `SYNTAX_MAP`
  (`AbstractSchemaTranslator.java:76`) and `STRING_ATTRIBUTE_NAMES` (`:75`) — are populated
  exclusively in the static initializer (`:2471-2610`) and read-only afterwards, so class
  initialization provides safe publication to all threads including the MINA I/O thread.
- **Per-instance ownership chain.** `init()` creates the `ConnectionManager`; its constructor
  builds the pools and `ServerDefinition`s from the per-instance configuration bean; no static,
  SPI lookup or framework holder references any of them; `dispose()` closes and nulls the whole
  chain. Pools cannot outlive one connector instance, and no two instances share anything.
- **The MINA I/O thread's only connector-owned reachable state is
  `ConnectorBinaryAttributeDetector.schemaTranslator`** (plain field, `ConnectorBinaryAttributeDetector.java:28`).
  No interleaving failure exists for it: the connector never has two requests in flight on one
  connection (every API call is synchronous), the field is written only on the operation thread
  between completed request/response cycles (`initializeSchemaTranslator`,
  `AbstractLdapConnector.java:469-472`, and after `test()`/`schema()` resets), and every read on
  the I/O thread happens while processing a message enqueued after the write through the API's
  synchronized session handoff, which supplies the happens-before edges. The `null` window during
  the initial schema fetch is intended (`isBinary` returns `false`, `:36-39`). Formally
  unsynchronized, practically serialized; no failing interleaving found.
- **No runtime schema mutation.** The schema registries the detector walks (`isBinaryAttribute`,
  `AbstractSchemaTranslator.java:1181-1223`) are loaded once in `initializeSchemaManager`
  (`AbstractLdapConnector.java:332-439`) before the translator is ever published. `createFauxAttributeType`
  (`AbstractSchemaTranslator.java:623-628`) builds a detached `AttributeType` and registers nothing;
  `patchSchemaManager` is a no-op in this fork; `connection.setSchemaManager`/`loadSchema` are
  commented out (`AbstractLdapConnector.java:401-402`).
- **Pooled-connection per-operation state.** No `bind`, `unBind`, `setTimeLimit`, `setSizeLimit`,
  `setSchemaManager` or `loadSchema` call reaches a pooled connection outside the pool's
  connect/close paths (grep-verified); `isAuthenticated` is established once at connect and never
  re-evaluated per operation. `returnConnection` no-ops for slot connections by design
  (`ServerConnectionPool.java:645-666`), so "handing the connection to the next operation" is the
  intended cross-use.
- **`ServerConnectionPool.getConnection` bookkeeping** (`:116-214`): `attempt` is reset at the top
  of every call (`:120-122`), so the was-tried state cannot leak between invocations; `active` and
  `downTimestamp` persist by design (server stickiness and failover back-off); the `servers` list
  is final and mutated only during construction; `closeServerConnection` nulls the slot after
  close; `reconnect` tears down before re-opening within a single call.
- **Strategy objects.** All three search strategies are created per operation
  (`chooseSearchStrategy`/`getDefaultSearchStrategy`, `AbstractLdapConnector.java:825-907`); their
  mutable fields (`cookie`, `lastListSize`, `retryAttempts`, `connection`, counters,
  `isCompleteResultSet`) are per-search. `ModifyTimestampSyncStrategy` holds no per-sync state
  (`useTimestampFraction` is constructor-set). `ConnectionLog`, `OperationLog`, `LdapUtil`,
  `ErrorHandler`, `GuardedStringValue`, `LdapObjectClasses`, `LdapFilterTranslator`,
  `EDirectoryLdapFilterTranslator`, `EDirectorySchemaTranslator` and `EDirectoryLdapConnector`
  carry no mutable instance state; `ReferenceAttributeTranslator` is created per object
  translation (`AbstractSchemaTranslator.java:1460`).
- **`ConnectionManager.rootDse`/`supportedControls`** and the derived
  `usePermissiveModify`/`useTreeDelete` caches (`AbstractLdapConnector.java:491-533`) live for the
  instance lifetime — by-design staleness, not a defect for a single eDirectory tree, whose
  replicas report the same control set.
- **Association-set lazy init** (`getObjectAssociationSets`/`getSubjectAssociationSets`,
  `AbstractSchemaTranslator.java:2612-2634`) is unsynchronized but per-instance, called only from
  the single operation thread, and idempotent (`constructAssociationSets` derives both maps from
  the configuration alone); `saturateAssociationHolders` (`:326-368`) mutates only per-instance
  holders during schema translation.
- **`SystemSchemaLoader`**: `RESOURCE_MAP` is a static final immutable map; the instance schema is
  built in the constructor; a fresh loader per `initializeSchemaManager` call. Stream handling
  matches the prior review's clean verdict.
- **Dead declarations with no effect:** `SimplePagedResultsSearchStrategy.java:61` declares a
  `private LdapNetworkConnection connection` that shadows `SearchStrategy`'s protected field and is
  never assigned (the inherited field is used throughout); `VlvSearchStrategy.java:279`
  (`if (connection == null)`) is unreachable after `connectionReconnect` (which throws rather than
  return null). `brutalSearch` (`ConnectionManager.java:237-245`) has no callers in this fork.
- **No threads, ThreadLocals or executors** are started anywhere under `src/main/java` — the MINA
  I/O threads of the Directory API are the only foreign threads, reached solely through the
  connection objects analysed above.
