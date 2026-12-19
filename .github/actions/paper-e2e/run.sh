#!/usr/bin/env bash
# $1 is the Plugwright server directory, remaining arguments go to Gradle.
set -euo pipefail
server=${1:?pass the Plugwright server directory}
shift
fixture="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$(dirname "$server")"
# GITHUB_ENV cannot set NODE_OPTIONS. Scope the adapter to this one run.
NODE_OPTIONS="${NODE_OPTIONS:-} --require=\"$fixture/client.cjs\"" \
  ./gradlew --no-daemon "$@" 2>&1 | tee "$server-e2e.log"
python3 "$fixture/check.py" "$server/logs/latest.log"
