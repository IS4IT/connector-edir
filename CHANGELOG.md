# Changelog

All notable changes to this connector are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow
[Semantic Versioning](https://semver.org/). A release's notes on GitHub are its section of this file.

## [Unreleased]

### Added

- Supported on midPoint 4.11 (ConnId framework 1.7, Java 25); tested with 4.11.1. CI builds and
  tests on Java 25 as well.

### Security

- The salt of a salted password hash (`passwordHashAlgorithm` `SSHA` and the other salted schemes)
  comes from `SecureRandom`. It came from a `java.util.Random` seeded with the current millisecond, so
  every password hashed in the same millisecond got the same salt. Not affected: the default, `none`,
  which the README recommends for eDirectory.

## [3.0.0] - 2026-12-18

The first release of this connector under its own version line. Earlier builds carried the version of
Evolveum's connector-ldap they were taken from (up to 3.9.3-SNAPSHOT); 3.0.0 is newer than all of them,
despite the lower number. midPoint registers it as a new `ConnectorType`, so move each resource's
`connectorRef` to it (README, "Installing").

### Added

- `EDirectoryLdapConnector`, restored from Evolveum's connector-ldap, with the generic LDAP and AD
  connectors removed. The bundle is `com.evolveum.polygon.connector-edir`, so it can be deployed next to
  the connector-ldap midPoint ships.
- eDirectory 9.3 syntaxes, including Replica Pointer and Octet List, which are written as binary.
- User and group object classes derived from the configured ones are recognised as such.
- Group membership is written on both sides: `member` on the group, `groupMembership` (and
  `equivalentToMe` with `manageEquivalenceAttributes`) on each member.
- Display names and help texts for the configuration properties; `port` is offered in the resource wizard.
- Release builds with an SBOM and build provenance attestations.
- Supported on midPoint 4.8.9 and later (ConnId framework 1.6.0.0), on Java 17 and 21.

### Changed

- The configuration property `timeout` is now `globalTimeout`.
- Only the `modifyTimestamp` synchronization strategy is offered, the only one this connector implements.
- `allowUntrustedSsl` defaults to `false`, and LDAPS and StartTLS server certificates are checked for
  trust and host name (Apache Directory API 2.1.9, MINA 2.2.10). See README, "Upgrading: LDAPS and
  StartTLS certificates are now checked".
- `port` and the base context are validated, and validation errors say what is wrong.

### Fixed

- Searching by `__NAME__` no longer fails with a NullPointerException.
- Filtering on `__ENABLE__=true` matches accounts that were never disabled; `__ENABLE__` and
  `__LOCK_OUT__` are attached to user object classes only, and `__LOCK_OUT__` is reported correctly when
  `attributesToGet` is given.
- A truncated search is no longer reported as complete, and a failed single-entry search is no longer
  read as "not found".
- A failed search or live sync abandons its search and returns its connection; a connection whose bind
  failed is closed.
- Live sync stops when the handler asks it to.
- Add and modify are logged as successful only when they are, and the add request is logged before the
  password is decrypted.
- Server limits and "other" result codes are classified by what they are.
- `pagingBlockSize` below 1 is refused; spaces around keys and values in server definitions are ignored;
  a root DSE without `supportedControl` is treated as supporting no control.
