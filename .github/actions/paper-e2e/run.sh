#!/usr/bin/env bash
# $1 is the disposable server directory. The remaining arguments after the optional
# client and profile switches are passed to Gradle unchanged.
set -euo pipefail
server=${1:?pass the Plugwright server directory}
shift
fixture="$(cd "$(dirname "$0")" && pwd)"
export PAPER_E2E_INSTALL="$fixture/install-minecraft-data.cjs"
build="$(dirname "$server")"
mkdir -p "$build"
client=
case "${1:-}" in
  --shared-client|--shared-client=e2e-host)
    suite=e2e
    if [[ "$1" == *=* ]]; then suite=${1#*=}; fi
    shift
    source="$(dirname "$build")/src/test/$suite"
    client="$build/paper-client/$suite"
    [[ -d "$source" && ! -f "$source/package.json" && ! -f "$source/package-lock.json" ]] || {
      echo "Expected $source with no local npm manifests for the shared client" >&2
      exit 1
    }
    # Keep the original depth for fixture URLs. Deleted scenarios must not survive the next run.
    mkdir -p "$client"
    rsync -aI --delete --exclude /node_modules "$fixture/client/" "$source/" "$client/"
    ;;
esac
profile=
if [[ "${1:-}" == --profile ]]; then profile=--profile; shift; fi
./gradlew --no-daemon "$@" 2>&1 | tee "$server-e2e.log"
if [[ -n "$client" ]]; then
  cmp "$fixture/client/package-lock.json" "$client/package-lock.json"
fi
python3 "$fixture/check.py" "$server/logs/latest.log" ${profile:+"$profile"}
