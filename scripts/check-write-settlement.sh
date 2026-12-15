#!/usr/bin/env bash
#
# check-write-settlement.sh — operator verifier for the packaged PostgreSQL writer settlement v1
# contract (#1285 §A.3).
#
#   DP_WRITER_JDBC_URL=jdbc:postgresql://<writer-host>:5432/<db> \
#   DP_WRITER_USER=<writer-runtime-login> DP_WRITER_PASSWORD=<password> \
#     ./scripts/check-write-settlement.sh
#
# Runs WriterCompatibilityCli from the packaged application jar (default
# modules/app/build/libs/datapipelines-app.jar, or $DATAPIPELINES_APP_JAR) WITHOUT starting Spring.
# Connection settings are read from the environment only; arguments and embedded URL credentials
# are rejected. Exit 0: stdout "OK writer_contract_version=1" (empty stderr). Exit 1: stderr
# "INCOMPATIBLE" (empty stdout). Exit 2: stderr "UNAVAILABLE" (empty stdout).
# DATAPIPELINES_REPORT_JAVA_OPTS, when set, holds extra JVM options (e.g. -Djava.io.tmpdir=<dir>).
set -euo pipefail

main() {
    if [[ $# -gt 0 ]]; then
        printf 'UNAVAILABLE\n' >&2
        return 2
    fi
    local root jar
    root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
    jar="${DATAPIPELINES_APP_JAR:-$root/modules/app/build/libs/datapipelines-app.jar}"
    if [[ ! -f $jar ]]; then
        printf 'UNAVAILABLE\n' >&2
        return 2
    fi
    local -a jvm_opts=()
    read -r -a jvm_opts <<<"${DATAPIPELINES_REPORT_JAVA_OPTS:-}"
    java ${jvm_opts[@]+"${jvm_opts[@]}"} \
        -Dloader.main=co.datapipelines.application.admission.WriterCompatibilityCli \
        -jar "$jar"
}

main "$@"
exit $?
