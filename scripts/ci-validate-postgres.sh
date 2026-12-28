#!/usr/bin/env bash
set -euo pipefail

if (( $# != 1 )); then
    echo "Usage: $0 <directory containing the CI boot JAR>" >&2
    exit 2
fi
shopt -s nullglob
jars=("$1"/*.jar)
if (( ${#jars[@]} != 1 )); then
    echo "Expected exactly one boot JAR in $1." >&2
    exit 1
fi

port=${PORT:-8080}
log=$(mktemp)
java -jar "${jars[0]}" --server.address=127.0.0.1 --server.port="$port" >"$log" 2>&1 &
api_pid=$!
# Invoked by the EXIT trap.
# shellcheck disable=SC2329
cleanup() {
    local status=$1
    kill "$api_pid" 2>/dev/null || true
    wait "$api_pid" 2>/dev/null || true
    if (( status != 0 )); then
        tail -n 150 "$log" >&2
    fi
    rm -f -- "$log"
}
trap 'cleanup "$?"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

deadline=$((SECONDS + 180))
while (( SECONDS < deadline )); do
    if ! kill -0 "$api_pid" 2>/dev/null; then
        echo "The API exited before PostgreSQL readiness." >&2
        exit 1
    fi
    if response=$(curl --fail --silent --noproxy '*' --max-time 3 \
        "http://127.0.0.1:$port/actuator/health/readiness") &&
        grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' <<<"$response"; then
        printf 'The built API is ready against PostgreSQL.\n'
        exit 0
    fi
    sleep 2
done

echo "Timed out waiting for PostgreSQL readiness." >&2
exit 1
