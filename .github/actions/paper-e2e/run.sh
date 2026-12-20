#!/usr/bin/env bash
# $1 is the Plugwright server directory, remaining arguments go to Gradle.
set -euo pipefail
server=${1:?pass the Plugwright server directory}
shift
fixture="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$(dirname "$server")"
export PAPER_E2E_INSTALL="$fixture/install-minecraft-data.cjs"
./gradlew --no-daemon "$@" 2>&1 | tee "$server-e2e.log"
python3 "$fixture/check.py" "$server/logs/latest.log"
