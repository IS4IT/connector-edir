#!/usr/bin/env bash
# Copyright (c) 2026 IS4IT
#
# SPDX-License-Identifier: Apache-2.0
#
# Download the parent POM, dependencies and plugins before the real build, retrying on failure.
#
# Usage: resolve-dependencies.sh [maven options...]   e.g. -Psbom, so the profile's plugins come too
#
# connector-parent and connector-common come only from nexus.evolveum.com, which now and then does not
# answer a hosted runner's connect within the timeout. Maven does not retry a connect timeout itself, so
# without this the build fails before it starts. Retrying here, and not the build, keeps a real test
# failure from running twice. What is downloaded stays in ~/.m2 for the build that follows.
set -euo pipefail

attempts=4
for attempt in $(seq 1 "$attempts"); do
    if mvn -B -ntp -q "$@" dependency:go-offline; then
        exit 0
    fi
    if [[ "$attempt" -lt "$attempts" ]]; then
        echo "::warning::Resolving dependencies failed (attempt $attempt of $attempts); retrying in $((attempt * 20)) s."
        sleep $((attempt * 20))
    fi
done
echo "::error::Could not resolve dependencies after $attempts attempts."
exit 1
