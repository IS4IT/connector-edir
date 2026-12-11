# 02 — Core config

**Scope.** `AbstractLdapConfiguration` (~1329 lines, the whole configuration bean: ~65
`@ConfigurationProperty` getters, a 3-check `validate()`, a defaults/timeout-derivation
`recompute()`), `LdapConstants` (flat constant holder), `GuardedStringValue` (LDAP `Value` wrapper
around ConnId `GuardedString`). Cross-references into `connection/ServerConnectionPool`,
`connection/ServerDefinition`, `search/SearchStrategy`, `search/SimplePagedResultsSearchStrategy`
and `schema/AbstractSchemaTranslator` are cited only as evidence for where a configuration value
actually lands.

**Fork classification** (checked with `git diff --quiet refs/remotes/upstream/master HEAD -- <file>`):

| file | vs upstream |
|---|---|
| `AbstractLdapConfiguration.java` | DIFFERS — 8 hunks: copyright; `port` `int`→`Integer` (+`required=true`); `timeout`→`globalTimeout` rename; `required=true` added to `connectionSecurity`, `authenticationType`, `bindDn`, `bindPassword`; `synchronizationStrategy.allowedValues` narrowed to none/auto/modifyTimestamp (c00de6e); `allowUntrustedSsl` default flipped true in 2869853 and restored to false in 9775a0a |
| `LdapConstants.java` | DIFFERS only by deleting the upstream `COMMON_ASSOCIATION_PAIRS` block (its only consumer, `DiscoverConfigurationOp`, is gone) — otherwise byte-identical |
| `GuardedStringValue.java` | IDENTICAL |

Two commits since `fd4d1c4` touched the config class: `9775a0a` (SSL default) and `c00de6e`
(sync dropdown). `1dc1aa0` touched the README.

## Prior findings — disposition

| prior finding (old loc) | status | evidence |
|---|---|---|
| `blocker` allowUntrustedSsl defaults to true → NoVerificationTrustManager for ssl/starttls (old :99) | **FIXED** | `9775a0a` "Restore allowUntrustedSsl default to false" flips the field back; current `AbstractLdapConfiguration.java:99` reads `private boolean allowUntrustedSsl = false;`. No post-review commit touched the field (only `c00de6e`, a different hunk). Help text `edirectory/Messages.properties:38` ("If set to false (which is default and recommended)") is accurate again; the rig sets the property explicitly (`EDirTestSupport`, resource template), so nothing depended on the flipped default. The second half of the fix request — a README migration note — was **not** done (README has no `allowUntrustedSsl` mention), but with the default restored nothing is lost by a text-book migration, so the substantive defect is closed. |
| `major` `port < 0` auto-unboxes a cleared `Integer port` → raw NPE out of `validate()`, same null reaches `ServerDefinition.copyAllFromConfiguration():111` (old :1246) | **STILL OPEN** | `AbstractLdapConfiguration.java:1249` is still `if (port < 0 \|\| port > 65535)` with no null check; `recompute():1300-1313` still does not default `port`; `ServerDefinition.java:111` still assigns `configuration.getPort()` (Integer) into the `int port` field. ConnId allows a UI/XML-cleared property to arrive as null → `NullPointerException` instead of `port.illegalValue`. **[fork]** — upstream's `port` is primitive `int`; the unbox hazard exists only here. |
| `major` README migration omits the `timeout` → `globalTimeout` rename (old :132) | **FIXED** | `1dc1aa0` "Correct the documentation against what the code now does" added the section "Other properties this fork renamed" (README.md:51-56), covering the rename and explicitly noting per-server `timeout=` inside `servers` is unchanged — matching `ServerDefinition.java:161`. |
| `minor` checkAliveTimeout consumed nowhere, liveness check is a deliberate no-op, property not flagged OBSOLETE (old :179) | **STILL OPEN** | `getCheckAliveTimeout()` (`AbstractLdapConfiguration.java:744`) is the only reference in `src/main/java`; `AbstractLdapConnector.checkAlive():2197-2207` still always "pretends" OK. `edirectory/Messages.properties:67-68` has no OBSOLETE marker (contrast `checkAliveRootDse` at :70-71). **[upstream]** — upstream `checkAlive()` is the same no-op. |
| `minor` `CONF_PROP_NAME_AUX_OBJECT_CLASSES` holds `"attributesNotReturnedByDefault"` (old :585) | **STILL OPEN** | `AbstractLdapConfiguration.java:585` still `public static final String CONF_PROP_NAME_AUX_OBJECT_CLASSES = "attributesNotReturnedByDefault";`, 12 lines below the real constant. **[upstream]** |
| `minor` `host.blank` / `port.illegalValue` / `baseContext.invalidDn` missing from both Messages.properties; operator sees the literal key as the message (old :1274) | **STILL OPEN** | Keys referenced at `AbstractLdapConfiguration.java:1248`, `:1250`, `:1260`; a repo-wide grep finds them in no `.properties` file. Compounding: the non-edirectory `.../connector/ldap/Messages.properties` is never loaded by ConnId at all (99-summary), so any fix must land in the edirectory bundle. **[upstream]** |
| `minor` blank baseContext rejected, null baseContext silently accepted → whole-DIT searches via empty DN (old :1249) | **STILL OPEN** | `AbstractLdapConfiguration.java:1252` still `if (baseContext != null) { validateBaseContext(); }`. **[upstream]** |
| `minor` bindDn/bindPassword annotated `required=true` but unvalidated → anonymous bind accepted as [Public], reported as a successful test (old :663) | **STILL OPEN** | `validate():1246-1257` still checks only host/port/baseContext; `ServerConnectionPool.bind():517-533` still builds an empty DN and omits credentials when `bindPassword == null`. **[fork]** — the `required=true` annotations creating the mismatch are fork-added (upstream `@ConfigurationProperty(order = 8/9)` without `required`); the underlying anonymous-bind acceptance is upstream behaviour. |
| `minor` usePermissiveModify / useTreeDelete are the only enum properties without `allowedValues`; typo survives to first update/delete (old :928) | **STILL OPEN** | Getters at `AbstractLdapConfiguration.java:928-936` and `:938-946` still have no `allowedValues`; the downstream fail-fast is `AbstractLdapConnector.isUsePermissiveModify():491-503` (default branch throws) / `isUseTreeDelete()`. **[upstream]** |
| `minor` getMemberOfAllowedValues() returns the live array; shouldValueBeIncluded writes the baseContext fallback back into the config mid-search; `{null}` → NPE on next value (old :1158) | **STILL OPEN** | Getter `AbstractLdapConfiguration.java:1160-1168` still returns the internal array; `AbstractSchemaTranslator.shouldValueBeIncluded():1791-1795` still calls `configuration.setMemberOfAllowedValues(allowedValues)` with `new String[]{ configuration.getBaseContext() }` — `null` when baseContext is unset — and the very same invocation hits `Predicate.not(String::isEmpty)` at `:1801-1802` → NPE on the first memberOf value. **[upstream]** |

Totals: 10 prior findings — **2 fixed, 8 still open, 0 wrong**.

Carried forward as known-open (per instructions, not re-counted): live sync can never emit DELETE
(`ModifyTimestampSyncStrategy` hardwires `CREATE_OR_UPDATE`); wizard discovery silently does nothing
(`DiscoverConfigurationOp` behind commented-out `//@Override`).

## New findings

- `minor | src/main/java/com/evolveum/polygon/connector/ldap/AbstractLdapConfiguration.java:113 | authenticationType documents "SASL-GSSAPI" (javadoc, and help text in both Messages.properties:41), but no SASL code exists anywhere in the connector — ServerConnectionPool.bind():517-533 always issues a simple bind — so an admin selecting the documented Kerberos mechanism gets a silent simple-bind attempt with a Kerberos principal in the DN field: the bind fails with a misleading invalid-credentials error, or with a DN-shaped principal authenticates in cleartext simple bind, with no configuration error ever raised | correct the javadoc and both help texts to "simple", and reject any other value in validate() (or implement SASL) — [upstream]`

- `minor | src/main/java/com/evolveum/polygon/connector/ldap/AbstractLdapConfiguration.java:1001 | changeLogBlockSize (and :1011 changeNumberAttribute) are @ConfigurationProperty fields with no consumer in this fork — changeNumberAttribute's only reader was the deleted SunChangelogSyncStrategy (upstream), changeLogBlockSize has none even upstream — yet both are rendered in midPoint's resource config UI, so an operator tuning them changes nothing while believing sync batching is configured | drop both properties or mark them OBSOLETE in javadoc and help text like referralStrategy/checkAliveRootDse — [fork] (changeLogBlockSize dead upstream too)`

- `minor | src/main/java/com/evolveum/polygon/connector/ldap/AbstractLdapConfiguration.java:1209 | getAttributesNotReturnedByDefault() and getAuxiliaryObjectClasses() both declare @ConfigurationProperty(order = 63) (the latter is the same copy/paste that produced the wrong CONF_PROP_NAME constant at :585), so the ordering metadata that midPoint sorts config fields by is ambiguous for the two related list properties and the pair can render in either order depending on framework version; lastLoginDateAttribute (64) and logSchemaErrors (65) sit one apart from a duplicate | renumber 63/64/65 and fix the constant — [upstream]`

- `minor | src/main/java/com/evolveum/polygon/connector/ldap/AbstractLdapConfiguration.java:199 | numeric properties accept zero/negative and the values go straight into LDAP machinery: maximumNumberOfAttempts=0 makes the loop at AbstractLdapConnector.searchSingleEntry():2120 never execute, so every UID resolution on update/rename/delete reports the existing entry as not-found instead of failing validation; pagingBlockSize (851, default 100) is sent unvalidated as the PagedResults control size (SimplePagedResultsSearchStrategy:275), where 0 per RFC 2696 means "no size limit" — the opposite of what a user setting a small page intends — and negatives yield a server protocol error; timeout properties have no lower bound in recompute():1300-1313 | bound-check maximumNumberOfAttempts ≥ 1 and pagingBlockSize ≥ 1 in validate(), reject negative timeouts in recompute() — [upstream]`

## Verified clean

- `recompute()` timeout derivation is idempotent and the pre-3.3 lone-`connectTimeout` promotion is
  correct (`:1295-1313`); re-running on the same bean does not drift.
- `connectionSecurity` cannot silently downgrade: unknown values throw `ConfigurationException` at
  pool config time (`ServerConnectionPool.java:392-404`); the match is case-sensitive, so `"SSL"`
  fails loudly rather than binding plaintext.
- `passwordReadStrategy` and `passwordHashAlgorithm` unknown values fail fast with named errors
  (`AbstractSchemaTranslator.java:499`, `:1580`, `:2024-2026`); `hashBytes` covers the sha/md5 family
  and never NPEs on `md`.
- `pagingStrategy` null default is handled (`AbstractLdapConnector.java:829-831` defaults to `auto`),
  matching the javadoc's "Default value: auto".
- `attributesNotReturnedByDefault` / `auxiliaryObjectClasses` null defaults are null-guarded at
  every consumer (`AbstractSchemaTranslator.java:514`, `:2301`, `:2367`).
- `servers` parsing fails fast on malformed lines (`ServerDefinition.parse():139-141` throws on a
  clause without `=`) and the multi-server path null-guards `port` (`:148-153`) — only the
  single-server path is unguarded (prior finding #2).
- `GuardedStringValue` is secure in-memory **under current ConnId**: both 1.5.2.0 and 1.7.0.0-SNAPSHOT
  `GuardedString` declare **no** `toString()`, so the base `Value` created at `GuardedStringValue:36`
  holds the `Object.toString()` garbage string, not the secret; both LDAP write paths special-case the
  wrapper and decrypt at the last moment (`AbstractLdapConnector.java:1839-1847`, `:1859-1871`), and
  `dumpModifications()` prints the garbage string, not the password. See the caveat in Notes.
- `LdapConstants`: constants only, no runtime behaviour; the fork's only change is deleting
  `COMMON_ASSOCIATION_PAIRS`, whose sole consumer was removed with `DiscoverConfigurationOp`. The one
  wrong constant the prior review found lives in the configuration class (prior #5).

## Notes for cross-cutting passes

- **GuardedStringValue latent hazard.** Its safety is an accident of the ConnId API: it relies on
  `GuardedString` *not* declaring `toString()`. If a future ConnId version adds a cleartext
  `toString()`, `GuardedStringValue:36` materialises the password into the `Value` string at
  construction time — exactly what the class comment says it avoids — and every log path that prints
  values (`dumpModifications`, entry logs) would print the password. Symmetrically, any *new* LDAP
  write path that does not run `processEntryBeforeCreate`/`processModificationsBeforeUpdate` would
  send the literal string `org.identityconnectors.common.security.GuardedString@…` to the directory
  as a password value. Worth a guard in a hardening pass.
- **Cross-thread state (suspected, not adjudicated here).** `ServerConnectionPool:421` hands the
  configuration to `ConnectorBinaryAttributeDetector`, which the Apache Directory API invokes from the
  MINA I/O thread (per CLAUDE.md the one genuine cross-thread consumer). Additionally
  `AbstractSchemaTranslator.shouldValueBeIncluded():1795` *mutates* the shared configuration array
  during arbitrary search threads; harmless while ConnId keeps connector instances single-threaded,
  but it is a second place where the config bean is written after `validate()`/`recompute()`.
- **Dead `groupObjectClasses` property.** `AbstractLdapConfiguration.java:545` (`protected String[]
  groupObjectClasses = { }`) has no consumer in the fork; upstream used it only in
  `DiscoverConfigurationOp` for `managedAssociationPairs` suggestions. Its javadoc claims 'Default
  "groupOfNames"' while the default is `{ }`. This is part of the known-open wizard-discovery item,
  listed here so the property is not mistaken for live configuration.
- **Message-key fix location.** If prior #6 is fixed, the keys must go into
  `src/main/resources/com/evolveum/polygon/connector/ldap/edirectory/Messages.properties` — the
  sibling `.../connector/ldap/Messages.properties` is never loaded by ConnId (99-summary) and has
  already drifted.
- **Per-server secrets.** `servers` lines carry `bindPassword=` as plaintext inside a `String[]`
  property (`ServerDefinition.parse():160`), so secondary-server passwords sit in cleartext in the
  midPoint resource; inherent to the ConnId property type, belongs to the connection unit's report.
