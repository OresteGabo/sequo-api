#!/bin/sh
set -eu
export LC_ALL="${LC_ALL:-C}"

api_dir=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
pg_bin=${SEQUO_ACCEPTANCE_PG_BIN:-}
if [ -z "$pg_bin" ] && command -v pg_config >/dev/null 2>&1; then
    pg_bin=$(pg_config --bindir)
fi
if [ -z "$pg_bin" ]; then
    printf '%s\n' 'Set SEQUO_ACCEPTANCE_PG_BIN to the PostgreSQL server bin directory.' >&2
    exit 2
fi
for command_name in initdb pg_ctl createdb psql; do
    if [ ! -x "$pg_bin/$command_name" ]; then
        printf 'PostgreSQL command missing: %s\n' "$pg_bin/$command_name" >&2
        exit 2
    fi
done

port=${SEQUO_ACCEPTANCE_PG_PORT:-55499}
case "$port" in
    ''|*[!0-9]*) printf '%s\n' 'Use a numeric SEQUO_ACCEPTANCE_PG_PORT.' >&2; exit 2 ;;
esac
test_dir=$(mktemp -d "/tmp/sequo-library-test.XXXXXX")
cleanup() {
    "$pg_bin/pg_ctl" -D "$test_dir/data" -m fast -w stop >/dev/null 2>&1 || true
    rm -rf -- "$test_dir"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

"$pg_bin/initdb" -D "$test_dir/data" -A trust -U sequo_fixture --no-locale -E UTF8 >/dev/null
if ! "$pg_bin/pg_ctl" -D "$test_dir/data" -l "$test_dir/postgres.log" \
    -o "-h 127.0.0.1 -p $port -k $test_dir -c shared_buffers=32MB -c max_connections=30" -w start; then
    tail -n 25 "$test_dir/postgres.log" >&2
    exit 1
fi
"$pg_bin/createdb" -h 127.0.0.1 -p "$port" -U sequo_fixture sequo_product_library_acceptance

cat > "$test_dir/gradle-test-limits.gradle" <<'LIMITS'
gradle.projectsEvaluated {
    rootProject.allprojects { project ->
        project.tasks.withType(org.gradle.api.tasks.testing.Test).configureEach {
            maxParallelForks = 1
            maxHeapSize = "640m"
        }
    }
}
LIMITS

cd "$api_dir"
env -i "HOME=$HOME" "PATH=$PATH" "JAVA_HOME=${JAVA_HOME:-}" "TMPDIR=${TMPDIR:-/tmp}" \
    "GRADLE_USER_HOME=${GRADLE_USER_HOME:-$HOME/.gradle}" \
    "SPRING_PROFILES_ACTIVE=test" "SPRING_CONFIG_LOCATION=classpath:/" \
    "SEQUO_LIBRARY_ACCEPTANCE_DB_URL=jdbc:postgresql://127.0.0.1:$port/sequo_product_library_acceptance" \
    ./gradlew --no-daemon --offline --no-configuration-cache --max-workers=1 \
    -Dorg.gradle.jvmargs=-Xmx1024m -Pkotlin.compiler.execution.strategy=in-process \
    --init-script "$test_dir/gradle-test-limits.gradle" test \
    --tests '*ProductLibraryPostgresAcceptanceTest' \
    --tests '*ProductLibraryHttpTest' \
    --tests '*ProductLibrarySuggestionHttpTest' \
    --tests '*ProductLibrarySuggestionSnapshotTest' \
    --tests '*ProductLibraryOfferEvidenceTest' \
    --tests '*ReviewedPackagedOfferLinkHttpTest' \
    --tests '*PackagedItemOffersHttpTest' \
    --tests '*EndpointMappingAuditTest'

"$pg_bin/psql" -h 127.0.0.1 -p "$port" -U sequo_fixture -d sequo_product_library_acceptance \
    -At -v ON_ERROR_STOP=1 -c "select 'Applied Flyway migrations: ' || count(*) from flyway_schema_history where success"
