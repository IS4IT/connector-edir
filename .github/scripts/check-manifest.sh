#!/usr/bin/env bash
# Copyright (c) 2026 IS4IT
#
# SPDX-License-Identifier: Apache-2.0
#
# Check the bundle identity midPoint reads from the connector jar's manifest.
#
# Usage: check-manifest.sh [expected-version]
#
# Reads the one connector jar in target/ (never the -sources jar, which is not a bundle) and fails when:
# - ConnectorBundle-FrameworkVersion is not 1.6.x. midPoint 4.8.9 to 4.10 ship framework 1.6.0.0 and
#   refuse a bundle that asks for 1.7 at startup; the connector then silently disappears. connector-parent
#   from 1.5.3.0 on brings 1.7 (see CLAUDE.md).
# - ConnectorBundle-Name is not com.evolveum.polygon.connector-edir. midPoint builds every resource's
#   configuration namespace from it, so a rename breaks every deployed resource.
# - an expected version is given and ConnectorBundle-Version differs from it (the release passes the tag).
set -euo pipefail

shopt -s nullglob
jars=()
for jar in target/connector-edir-*.jar; do
    [[ "$jar" == *-sources.jar ]] || jars+=("$jar")
done
if [[ ${#jars[@]} -ne 1 ]]; then
    echo "::error::expected exactly one connector jar in target/, found ${#jars[@]}: ${jars[*]-}"
    exit 1
fi
jar="${jars[0]}"

manifest="$(unzip -p "$jar" META-INF/MANIFEST.MF | tr -d '\r')"
value() {
    printf '%s\n' "$manifest" | sed -n "s/^$1: //p"
}

framework="$(value ConnectorBundle-FrameworkVersion)"
name="$(value ConnectorBundle-Name)"
version="$(value ConnectorBundle-Version)"
echo "$jar: name=$name version=$version framework=$framework"

failed=0
if [[ "$framework" != 1.6.* ]]; then
    echo "::error::ConnectorBundle-FrameworkVersion is '$framework', not 1.6.x; midPoint 4.8 and 4.10 would refuse the bundle."
    failed=1
fi
if [[ "$name" != "com.evolveum.polygon.connector-edir" ]]; then
    echo "::error::ConnectorBundle-Name is '$name'; a renamed bundle invalidates every deployed resource's namespace."
    failed=1
fi
if [[ $# -ge 1 && "$version" != "$1" ]]; then
    echo "::error::ConnectorBundle-Version is '$version', expected '$1'."
    failed=1
fi
exit "$failed"
