# connector-edir
Polygon/ConnId EDirectory Connector based on ApacheDS client SDK

This connector restores the EDirectoryLdapConnector, which was removed from Evolveum's
[connector-ldap](https://github.com/Evolveum/connector-ldap) a few years ago. See
https://docs.evolveum.com/connectors/connectors/com.evolveum.polygon.connector.ldap.edirectory.EDirectoryLdapConnector/
for the details.

It is built from a stripped copy of connector-ldap: the generic LDAP connector and the AD
connector are removed, and the shared base classes keep their package and layout, so commits
to the common code base can still be cherry-picked in both directions.

## Requirements

* **midPoint 4.8.9 or later**, including 4.9, 4.10 and 4.11, or a ConnId Java Connector Server
  with ConnId framework 1.6.0.0 or later. The bundle declares framework 1.6, which midPoint ships
  from 4.8.9 to 4.10; 4.11 ships 1.7 and loads 1.6 bundles. 4.8.0 to 4.8.8 come with ConnId 1.5
  and refuse to load it.
* **Java 17, 21 or 25**, whichever the midPoint or connector server runs on: 17 and 21 for midPoint
  4.8 and 4.10, 25 in the midPoint 4.11 image. CI builds and tests on all three.
* **eDirectory**; tested with 9.3.

Tested against midPoint 4.8.16, 4.10.3 and 4.11.1 with eDirectory 9.3 (the rig under `docker/`).

## Installing

Download `connector-edir-<version>.jar` from the
[Releases](https://github.com/IS4IT/connector-edir/releases) page, then:

* copy it to `/opt/midpoint/var/icf-connectors` on the midPoint server and/or
  `/connid-connector-server/bundles/` on the ConnId Java Connector Server
* restart midPoint and/or the ConnId Java Connector Server

To build it yourself instead, run `mvn clean package` (Java 17) and take
`target/connector-edir-<version>.jar` — that jar only, **not** the `-sources` jar
`maven-source-plugin` leaves beside it, which ConnId tries to parse as a bundle and fails on
at startup.

Every release registers in midPoint as a new `ConnectorType`, because midPoint tells
connector versions apart. After dropping in a new version, point each resource's
`connectorRef` at the new `ConnectorType` (by OID, or by stripping the `oid` attribute so the
filter resolves again, as in step 4 below), then remove the old jar.

There is a Docker test rig with eDirectory and midPoint under `docker/`; see `docker/README.md`.

### Verifying a release

Each release carries `connector-edir-<version>.jar.sha256`, a build provenance attestation
and an SBOM (`connector-edir-<version>.cdx.json`) attested against the jar. To check a
download:

```bash
sha256sum -c connector-edir-<version>.jar.sha256
gh attestation verify connector-edir-<version>.jar --repo IS4IT/connector-edir
gh attestation verify connector-edir-<version>.jar --repo IS4IT/connector-edir \
  --predicate-type https://cyclonedx.org/bom
```

The attestations prove the jar was built by this repository's release workflow from the
tagged commit.

## Live synchronization

Live sync finds changes by `modifyTimestamp` and `createTimestamp`; it is the only sync
strategy this connector has. Set up the resource and the live sync task with these limits
in mind:

* **Deletions are never reported.** Every change arrives as create-or-update, so accounts
  deleted in eDirectory are only noticed by reconciliation. Schedule one if deprovisioning
  depends on it.
* **The token comes from the clock of the machine running the connector,** not from
  eDirectory. Keep both on NTP: if the connector host runs ahead of the server, changes made
  in that gap are skipped.
* **Do not set `preciseTokenValue` in the resource's `liveSync` capability.** Every change of
  a run carries the token of the moment the run started, not a position of its own. With
  the setting, midPoint stores that token when a run is interrupted, and the changes it had
  not yet received are skipped for good. Without it, which is the default, an interrupted
  run is simply repeated.
* **Do not set `batchSize` on the live sync task.** A run that stops at the batch limit
  keeps the old token, for the same reason. If more changes are pending than the batch
  size, every run starts over from the same point and never gets past them.

## Passwords

Leave `passwordHashAlgorithm` at its default, `none`. The connector then sends a new password
as clear text over the TLS connection, and eDirectory hashes and stores it itself; it can only
set the Universal Password from a clear-text password. `SSHA` makes the connector send a salted
SHA-1 hash instead, which is weak against current password-cracking hardware and meant only for
directories that require pre-hashed passwords.

## Upgrading: LDAPS and StartTLS certificates are now checked

Earlier builds of this fork accepted any server certificate unless told otherwise, and even
with `allowUntrustedSsl=false` never checked which host a certificate was issued for. Both
gaps are closed, so **an existing resource may stop connecting after the upgrade.** For
`connectionSecurity` `ssl` or `starttls`, the server certificate must now:

* chain to a CA the JVM running the connector trusts. For an eDirectory tree that is usually
  the tree's own CA, which has to be imported into that truststore.
* name the address the connector connects to. The value of `host` (or of the per-server
  `host=` in `servers`) must appear as a Subject Alternative Name: a DNS name as a DNS SAN,
  an IP address as an IP SAN. A DNS SAN does not cover the matching IP address, or the
  other way round.

Before upgrading, check each resource. Where the certificate does not match, configure a
DNS name the certificate does contain, or have the certificate reissued with a SAN for the
configured address. The LDAP server presents the certificate selected in its LDAP Server
object, which is often one of the tree's default `SSL CertificateDNS` and `SSL CertificateIP`.

`allowUntrustedSsl=true` switches off both checks. It is meant for test setups such as the
rig under `docker/`, and leaves the bind password open to whoever answers on the port.

## Upgrading from the connector-ldap artifact id

This connector used to build as `connector-ldap`, which gave it the same ConnID bundle name
as Evolveum's own LDAP connector — the two could not be deployed to one MidPoint together.
It now builds as `connector-edir`, so the bundle name is
`com.evolveum.polygon.connector-edir` instead of `com.evolveum.polygon.connector-ldap`.

The Java package is unchanged, so `connectorType` is still
`com.evolveum.polygon.connector.ldap.edirectory.EDirectoryLdapConnector` and `connectorRef`
filters that match on it keep resolving. The configuration schema namespace does change,
because MidPoint builds it from the bundle name and the connector class. For every existing
resource:

1. Remove the old `connector-ldap-<version>.jar` from the connector directory and drop in
   `connector-edir-<version>.jar`.
2. **Delete the old `ConnectorType` object**, then restart MidPoint. This step is required,
   not just tidy-up: while a `ConnectorType` for `EDirectoryLdapConnector` still exists
   under the old bundle, MidPoint logs `Discovered ICF bundle in JAR:
   com.evolveum.polygon.connector-edir` but does not create a `ConnectorType` for it, and
   the new connector never becomes usable. After deleting it and restarting, the
   `connector-edir` bundle registers normally.
3. Rewrite the `<icfc:configurationProperties>` namespace in every eDirectory resource,
   from
   `.../icf-1/bundle/com.evolveum.polygon.connector-ldap/com.evolveum.polygon.connector.ldap.edirectory.EDirectoryLdapConnector`
   to the same URL with `connector-edir` in place of `connector-ldap`.
4. **Strip the `oid` attribute from each `connectorRef`.** MidPoint stores the OID it
   resolved the reference to, and step 2 gave the connector a new one, so a resource
   carrying the old OID no longer finds its connector. Exporting and re-importing does not
   fix this by itself — the export contains the stale `oid` alongside the filter. Removing
   the attribute lets the filter in step 5 resolve it again.
5. If a resource's `connectorRef` filter matches on `connectorType` alone, add
   `connectorBundle` to it. Both Evolveum's connector and this one can now be deployed
   together, so `connectorType` on its own is no longer unambiguous.

### Other properties this fork renamed

Independently of the bundle rename, this fork renamed the configuration property `timeout`
to `globalTimeout` (per-server `timeout=` inside the `servers` property is unchanged). A
resource carrying the old name fails on an unknown configuration property, so rename it in
the same pass.

Export the affected resources, rewrite them, re-import, and try it on a non-production
instance first.