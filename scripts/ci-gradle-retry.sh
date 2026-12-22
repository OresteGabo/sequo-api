#!/usr/bin/env bash
set -euo pipefail

log=$(mktemp)
trap 'rm -f -- "$log"' EXIT

maven_central_rate_limited() {
    # Inspect Gradle's failure summaries, excluding task output and stack traces.
    # Every reported failure must contain the Maven Central diagnostic to retry.
    LC_ALL=C awk '
        /^\* What went wrong:$/ { in_summary = 1; matched = 0; failures++; next }
        /^\* |^=+$/ { in_summary = 0 }
        in_summary && !matched && /Could not (GET|HEAD) \047https:\/\/(repo\.maven\.apache\.org|repo1\.maven\.org)\/maven2\/[^\047]+\047\. Received status code 429([[:space:]]|$)/ {
            matched = 1
            rate_limits++
        }
        END { exit !(failures > 0 && rate_limits == failures) }
    ' "$log"
}

# Keep Gradle's caches between attempts. The zero marks the final attempt.
for delay in 45 90 0; do
    if ./gradlew --console=plain "$@" 2>&1 | tee "$log"; then
        exit 0
    else
        statuses=("${PIPESTATUS[@]}")
    fi

    if (( statuses[1] != 0 )); then
        exit "${statuses[1]}"
    fi

    if (( delay == 0 || statuses[0] >= 128 )) || ! maven_central_rate_limited; then
        exit "${statuses[0]}"
    fi

    printf 'Maven Central returned HTTP 429. Retrying Gradle in %s seconds.\n' "$delay" >&2
    sleep "$delay"
done
