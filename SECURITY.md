# Security policy

## Reporting a vulnerability

Please do not report a vulnerability in a public issue. Use GitHub's private vulnerability reporting instead: on the repository's **Security** tab, choose **Report a vulnerability**. The report is visible only to the maintainers until an advisory is published.

The connector binds to eDirectory with an account that can usually create, change and delete users and groups, and it runs inside midPoint or a ConnId connector server. The reports that matter most are the ones that touch that:

- the bind password, or a password being set on an account, leaking into logs, exceptions or midPoint's operation results;
- TLS server certificate or host name checks that can be bypassed without `allowUntrustedSsl`;
- a value from midPoint (a name, a filter value, a DN) that makes the connector read, change or delete an entry other than the one meant, for example through filter or DN injection;
- group membership written to the wrong entries, or rights (`equivalentToMe`) granted that were not asked for;
- a vulnerable library the connector bundles.

A useful report names the connector version (the `ConnectorBundle-Version` in the jar's manifest, or the `connectorVersion` of midPoint's `ConnectorType`), the midPoint and eDirectory versions, how to reproduce it, and what an attacker gains.

Much of the code is shared with Evolveum's [connector-ldap](https://github.com/Evolveum/connector-ldap). A vulnerability in that shared part is reported to Evolveum as well, once it is understood.

## Supported versions

Fixes go into the next release, and only the latest release is supported. There are no backports to older versions.

## Checking what you run

Releases come with a SHA-256 checksum, build provenance and an SBOM; [Verifying a release](README.md#verifying-a-release) shows how to check them.
