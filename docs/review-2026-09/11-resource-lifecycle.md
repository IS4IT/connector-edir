# 11 — Resource lifecycle (cross-cutting)

## Method

Whole-repo scope over `src/main/java` plus both live suites. For every resource the connector owns —
`LdapNetworkConnection` (socket + TLS session + a private MINA connector with its processor), the
`SearchCursor`/`EntryCursor` opened on it (a SearchFuture registered per message ID in the connection's
future map), root-DSE fetches, classpath streams, and test facades — I traced acquire → every exit path:
normal return, throw, caller-handler exception, reconnect, timeout, dispose.

Mechanics: every `getConnection`/`returnConnection`/`.close()` call site (grep sweep, all read in
context), every `connection.search(...)`/`lookup`/`getRootDse` site, the three strategies' retry /
`continue OUTER` paths, `SystemSchemaLoader`'s streams, and the suites' facade disposal.

Calibration (as in the prior review): **pooled** connections are returned, not closed — a skipped
`returnConnection` leaves the connection held by its `ServerDefinition`, so it is retained, not leaked.
**`runAsStrategy=bind`** special connections are closed *by* `returnConnection` — the same skip leaks a
socket, TLS session and MINA processor thread per failed operation. **Cursor** leaks are real regardless
of pooling: the SearchFuture stays registered, no ABANDON is sent, and the server streams the remainder
of the result set into a long-lived connection.

Context for the verdict below: `git diff fd4d1c4..HEAD` touches no resource-relevant code in src/main —
only `AbstractLdapConfiguration` (ssl default) and three `edirectory/` files, which hold no connections
or cursors (`EDirectoryLdapConnector` writes exclusively through `modify()`, which releases from a
`finally`). All prior findings were expected to stand and each was re-verified against current code, not
assumed; one test finding was half-fixed. All main-code findings are upstream bugs by the fork's
classification (files byte-identical or rename-only vs `refs/remotes/upstream/master`) and belong in PRs
to Evolveum.

## Prior findings — current status

**1. blocker | connection/ServerConnectionPool.java:431-444 — STILL OPEN.**
Failed bind leaks a socket, TLS session and MINA processor thread. `connectServer()` creates and
connects the local `connection` at :431, `bind()` throws at :433, and the catch at :434-442 calls
`closeServerConnection(serverDef, "failed bind", e)` at :435 — but `serverDef.setConnection(connection)`
runs only at :444, *after* a successful bind, so `closeServerConnection`'s guard at :317
(`getConnection() != null`) is false and it logs "Not closing connection … there is no connection"
(:339). The connected local is dropped unclosed. Both bind failure modes route here: `LdapException`
from `connection.bind()` (:538) and non-SUCCESS `BindResponse` (:551); a malformed `bindDn` throws
`ConfigurationException` at :522 before any socket exists (no leak, but also no cleanup to skip).
This is the *pooled* path, i.e. configuration-independent: every failed bind of the pool's own
connection (wrong service password, intruder lockout) leaks. midPoint treats `ConnectionFailedException`
as a communication error and retries, so a wrong-password period accumulates sockets and threads until
the JVM restarts. **Fix:** close the local `connection` in the catch (its own guarded try), then rethrow.
[upstream]

**1b. blocker (runAs half) | connection/ServerConnectionPool.java:614-636 — STILL OPEN.**
`createSpecialConnectionBind()`: on a failed runAs bind, `closeServerConnection(server, …)` at :625
unbinds, closes and nulls the server's **shared pooled** connection — tearing down state unrelated to
the failure — while the fresh runAs `connection` from :621 is never closed. Inverted teardown: leak plus
collateral. Under `runAsStrategy=bind`, every failed runAs bind (wrong user password — deliberately
surfaced to the caller at :633 so midPoint does not retry) kills the pooled connection (next pooled op
reconnects — churn, log noise) and leaks one socket + TLS + MINA thread. **Fix:** close the local runAs
connection; leave the `ServerDefinition` alone. [upstream]

**2. major | search/DefaultSearchStrategy.java:83-179, SimplePagedResultsSearchStrategy.java:107-216,
VlvSearchStrategy.java:150-318 — STILL OPEN.**
No try/finally around the cursor in any of the three strategies. Any non-`LdapException`,
non-`CursorException` escape skips all cleanup: `handleResult()` (:104 / :134 / :181) calls the
caller-supplied `ResultsHandler` and `schemaTranslator.toConnIdObject()`; midPoint does throw out of its
handler (aborted search, object-count limits) and a malformed entry throws in translation. What leaks:
the cursor (future registered, no ABANDON, server streams the rest of the result set into the
connection) and the trailing `returnConnection()` (:181 / :234 / :338 — reached only on planned exits).
Pooled: connection retained by its `ServerDefinition`, cursor leak still real; runAs=bind: socket + TLS +
MINA thread per aborted search. `connect()` (SearchStrategy.java:270-276) stores the connection in a
field precisely so that every later `returnConnection` is skippable — this is the "releases outside try"
half of the old finding, same fix. **Fix:** wrap each strategy's `search()` body in try/finally:
`closeAbandonCursor` + `returnConnection` in the finally; the existing explicit closes can stay.
[upstream]

**3. blocker | LdapUtil.java:444-446 — STILL OPEN.**
`closeDoneCursor()` throws `ConnectorException("Closing search cursor that is not DONE (indicates bug
in LDAP connector)")` at :445, *before* `cursor.close()` at :448, and without a null check. At its two
live call sites (both `finally` blocks):
- `AbstractLdapConnector.searchSingleEntry:2187` — the throw (a) leaks the not-DONE cursor with no
  ABANDON, (b) pre-empts `returnConnection()` at :2189 (runAs connection leaked), and (c) masks the real
  exception the catch blocks just built: referral → `ConfigurationException` (:2171), `LdapException` →
  processed ConnId exception (:2181), `CursorException` → `ConnectorIOException` (:2184). Reachable on
  the `resolveDn` path of every update, rename and delete, because `uidAttribute` defaults to `GUID` so
  `resolveDn()` → `searchSingleEntry()` runs each time (:2061) — and its SearchRequest never calls
  `ignoreReferrals()`, unlike the strategies' `applyCommonConfiguration`.
- `SimplePagedResultsSearchStrategy.finishSearch:321` — masks the `CursorException`/`LdapException`
  just handled at :316-319, and NPEs outright when `searchCursor` is null (executeSearch returned null
  on a referral, :296).
- `SyncStrategy.searchSingleEntry:177` — same shape, dead code in this fork (see 7).
**Fix:** close first, complain second: unconditional `cursor.close()` inside the try, not-DONE downgraded
to `LOG.warn`, null-guarded. [upstream]

**4. major | sync/ModifyTimestampSyncStrategy.java:123-178 — STILL OPEN, one notch worse than reported.**
The `EntryCursor` from :123 is closed only on the success path (:171). `CursorException` (:139-142) and
`LdapException` (:174-177) return the connection but leak the cursor. Additional precision beyond the
prior write-up: any RuntimeException from `toConnIdObject()` (:163) or `handler.handle()` (:167) escapes
the try entirely (it catches only `LdapException`) with **both** the cursor open and the connection
unreturned. Live sync is the one ConnId operation whose caller handler is midPoint's
`SyncResultsHandler`, which throws on task shutdown — so an aborted sync under runAs=bind leaks the
connection outright, and on the pooled connection each aborted sync leaves another future registered.
**Fix:** try-with-resources (or finally) for the cursor, plus finally-returnConnection.
[upstream]

**5. major | connection/ConnectionManager.java:133-150 — STILL OPEN.**
`getConnection()`: the connection from :133 is dropped on both throw paths of the opportunistic root-DSE
block (:146 after a failed retry, :149 directly). Pooled: retained, harmless. runAs=bind: `rootDse` stays
null until one fetch succeeds, so while it fails *every* operation re-enters the block and leaks its
fresh runAs connection + MINA thread; and the retry branch at :142 calls `getConnectionReconnect` →
`ServerConnectionPool.getConnectionReconnect:280`, where `findServerDefinition()` returns null for a
special connection → `IllegalStateException("… probably a connector bug")` with the runAs connection
dropped on the floor. **Fix:** try/finally around the root-DSE block, returning the connection before
rethrowing; better, skip the fetch when a special connection is being handed out. [upstream]

**6. major | AbstractLdapConnector.java:1063-1145 — STILL OPEN.**
`create()` acquires at :1063 outside any try and releases at five scattered points (:1075, :1085, :1093,
:1112, and via `searchSingleEntry` at :1119, which returns it in its finally). The association path at
:1105-1110 — `resolveDn()` throwing `UnknownUidException`, or `updateAssociationsAttempt()` throwing
`InvalidAttributeValueException` — skips :1112 and leaks the connection on every membership-failing
create (runAs=bind: a real socket; pooled: retained). The mirror block at :1140-1143 is safe:
`searchSingleEntry` has already returned the connection by then. `create()` remains the only mutating
operation without the finally pattern that `modify()` (:1699), `deleteAttempt()` (:2026) and
`ldapRenameAttempt()` (:1294) already use. **Fix:** one try/finally around everything after :1063 with
a single `returnConnection`; delete the five scattered calls. Inert unless `managedAssociationPairs` is
configured, which is why this stays major. [upstream]

**7. minor | sync/SyncStrategy.java:150-190 — STILL OPEN (dead code).**
`searchSingleEntry()` closes its cursor only on the success path (:177); the "more than one entry"
`IllegalStateException` (:172) and both catches (:178, :181) leave it open. Unreachable today —
`fetchEntry`/`fetchEntryByUid` have had no callers since the fork stripped the other sync strategies —
but the methods are public and are the documented extension point for new strategies.
**Fix:** delete `fetchEntry`/`fetchEntryByUid`/`searchSingleEntry` as dead code, or try-with-resources.
[upstream]

**8. minor | search/SearchStrategy.java:178-182 — STILL OPEN.**
`executeSearch()` returns null on `LdapReferralException` after already returning the connection; all
three callers dereference immediately (DefaultSearchStrategy:87, SimplePagedResultsSearchStrategy:111,
VlvSearchStrategy:154) and `finishSearch` too (:302). The NPE escapes past every remaining
`returnConnection` (runAs: leak; pooled: retained) and in `finishSearch` additionally triggers the
`closeDoneCursor(null)` NPE in the finally at :321, discarding a search whose results were already
handled. Masking-and-crash more than leak, but the escape path is a real resource skip.
**Fix:** throw a typed "referral, no results" signal instead of returning null. [upstream]

**9. minor (tests) | TestEDirectory.java:96 / TestMidPointIntegration.java:144 (old loc) — PARTIALLY FIXED.**
c739479 ("Fix lifecycle and robustness gaps in the test suites") added
`@AfterClass(alwaysRun = true)` → `ConnectorFacadeFactory.getInstance().dispose()` to
`TestMidPointIntegration` (:165-170), giving `dispose()` and the whole `ConnectionManager.close()` chain
their first coverage. See New findings for the surviving half.

## New findings

`minor | src/test/java/com/evolveum/polygon/connector/ldap/TestEDirectory.java:98 | The eDirectory suite still has no @AfterClass: its ConnectorFacade (created at :98, `connector.test()` at :100 leaves a bound connection) is never disposed when the suite runs alone — the documented `mvn test -Dtest=TestEDirectory` — so the facade, its pooled connection and the MINA threads live until the surefire JVM exits, and dispose()/close() keeps zero coverage from this suite. In a combined `mvn test`, TestNG happens to order TestEDirectory before TestMidPointIntegration, and the factory-singleton `dispose()` in the latter cleans both — which is why this reads as half-fixed rather than fully fixed. | Add the same @AfterClass(alwaysRun = true) with the null-guarded facade-factory dispose to TestEDirectory.`

No other new findings: the fresh sweep (every `getConnection`/`returnConnection`/`close` call site,
every cursor/search/lookup site, streams, sockets, the HTTP client, the shadowed-field trap below)
produced only items already carried by the prior review, plus precision added to findings 4 and 5 above.

## Verified clean

- **`SystemSchemaLoader`** — untouched since the snapshot (`git diff fd4d1c4..HEAD` empty for it);
  both stream sites (:83-84 nested, :133-134 combined try-with-resources) still close correctly even
  when `reader.next()` throws. Static `RESOURCE_MAP` holds no handles.
- **`modify():1699`, `deleteAttempt():2026`, `ldapRenameAttempt():1294`** — connection returned from a
  `finally`. All eDirectory-specific writes (reciprocal `groupMembership`, `equivalentToMe`,
  association updates in `EDirectoryLdapConnector.postUpdate` and `updateAssociationsAttempt`) go
  through `modify()`.
- **`AbstractLdapConnector.initializeSchemaManager():339`** — takes a connection and never returns it,
  but passes `options == null`, so it is always a pooled connection. Correct under the pooling design.
- **`dispose():2209-2223`** — closes the manager before nulling it; `ServerConnectionPool` holds its own
  `configuration` reference, so the `isUseUnbind()` decision during close survives `configuration = null`.
- **`ConnectionManager.close()` / `ServerConnectionPool.close()` / `closeServerConnection()`** — iterate
  every pool and server, catch per connection, and `setConnection(null)` even when close throws.
  `test()`'s `TEST_MODE_FULL` connections are all tracked in their `ServerDefinition`s.
- **`ConnectionManager.parseSupportedControls():416` and `getRootDse(boolean):368`** — connections come
  from `defaultPool.getConnection(null)`, i.e. pooled; a dropped reference stays in the pool.
- **`connectConnection():494-499`** — half-built connection closed when `connect()` throws, close
  failure logged without masking the original error.
- **`executeSearch()`'s exception paths** (SearchStrategy.java:183-186) — return the connection before
  rethrowing; only the referral-null return (finding 8) is broken.
- **`setExplicitConnection` has no callers** in this fork — the explicit-connection branches of
  `connect()`/`connectionReconnect()` are dead code, so their quirks are unreachable.
- **Tests** — `EDirTestSupport`'s probe Socket (:216) and config InputStream (:123) are
  try-with-resources; `TestMidPointIntegration` reads `resource-edir.xml` through try-with-resources
  (:308) and builds one suite-scoped `HttpClient` (:137; Java 17 has no close API for it — acceptable in
  a test JVM).
- **Trap, not a leak** (recorded so it is not re-derived): `SimplePagedResultsSearchStrategy.java:61`
  declares `private LdapNetworkConnection connection;` shadowing the base
  `SearchStrategy.connection` (:64). It is never assigned and every lifecycle method lives in the base,
  so nothing leaks today — but the first SPR-local reconnect helper that assigns it would make the
  base's `returnConnection()` release a null connection and leak the real one. Delete the field.
- No streams, readers, threads, executors or temp files are created anywhere under `src/main/java`;
  the connector's only OS resources are `LdapNetworkConnection` and the cursors opened on it.
