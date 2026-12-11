#!/bin/sh
# Provision the PostgreSQL logins an installation runs as (#1236, docs/deployment.md §4.1.1).
#
#   provision-roles.sh            the metadata database's two logins: the RUNTIME login the application signs in as,
#                                 which owns nothing, and the MIGRATION login Flyway signs in as at start-up, which
#                                 comes to own the database and everything in it
#   provision-roles.sh sample     the sample-data loader's login, and the sample database if one is already there
#
# It creates the logins that do not exist and sets each one's password to the one given. It never drops anything and
# never touches a row, and running it again changes nothing, so both Compose files run it at every start. Against a
# database you host yourself, run it by hand, once per installation and once per password change:
#
#   PGHOST=… PGUSER=<administrator> PGPASSWORD=… PGDATABASE=datapipelines \
#   SPRING_DATASOURCE_USERNAME=dp_runtime SPRING_DATASOURCE_PASSWORD=… \
#   SPRING_FLYWAY_USER=dp_migrator SPRING_FLYWAY_PASSWORD=… deploy/postgres/provision-roles.sh
#
# PG* name the administrator and the database, as for psql. Needs psql 14 or newer (`\getenv`): a password reaches
# psql in its environment and the server over the connection, never on a command line `ps` can read.
set -eu
here=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)

die() { echo "provision-roles: $*" >&2; exit 1; }
need() { eval "value=\${$1:-}"; [ -n "$value" ] || die "$1 is not set — docs/deployment.md §4.1.1 lists what this step needs"; }

for key in PGHOST PGUSER PGPASSWORD PGDATABASE; do need "$key"; done

# -X: no ~/.psqlrc. Quiet: a NOTICE is not news, and nothing here may print what it was given.
# The search path is the administrator's own safety: no object another login left in the database is found by name.
run() { { echo 'SET search_path = pg_catalog, pg_temp;'; cat; } | psql -X -q -v ON_ERROR_STOP=1 -d "$1"; }

# A container's healthcheck can pass on the temporary server PostgreSQL initialises itself with; wait for the real one.
tries=0
until pg_isready -q -t 5; do
  tries=$((tries + 1))
  [ "$tries" -lt 30 ] || die "no PostgreSQL answered at $PGHOST"
  sleep 2
done

provision_login() { # name, password, kind
  echo "provision-roles: login $1"
  DP_LOGIN="$1" DP_PASSWORD="$2" DP_KIND="$3" run "$PGDATABASE" <<SQL
\\getenv dp_login DP_LOGIN
\\getenv dp_password DP_PASSWORD
\\getenv dp_kind DP_KIND
SELECT set_config('dp.login', :'dp_login', false), set_config('dp.password', :'dp_password', false),
       set_config('dp.kind', :'dp_kind', false) \\g /dev/null
\\i '$here/login.sql'
SQL
}

provision_owner() { # database, owner
  echo "provision-roles: database $1 belongs to $2"
  DP_OWNER="$2" run "$1" <<SQL
\\getenv dp_owner DP_OWNER
SELECT set_config('dp.owner', :'dp_owner', false) \\g /dev/null
\\i '$here/ownership.sql'
SQL
}

provision_metadata() {
  for key in SPRING_DATASOURCE_USERNAME SPRING_DATASOURCE_PASSWORD SPRING_FLYWAY_USER SPRING_FLYWAY_PASSWORD; do
    need "$key"
  done
  [ "$SPRING_DATASOURCE_USERNAME" != "$SPRING_FLYWAY_USER" ] ||
    die "SPRING_DATASOURCE_USERNAME and SPRING_FLYWAY_USER are the same login — they must be two"
  provision_login "$SPRING_DATASOURCE_USERNAME" "$SPRING_DATASOURCE_PASSWORD" application
  provision_login "$SPRING_FLYWAY_USER" "$SPRING_FLYWAY_PASSWORD" application
  provision_owner "$PGDATABASE" "$SPRING_FLYWAY_USER"
}

provision_sample() {
  for key in SAMPLE_PG_PROVISION_USER SAMPLE_PG_PROVISION_PASSWORD SAMPLE_PG_DB SAMPLE_DB_USER; do need "$key"; done
  case "$SAMPLE_PG_PROVISION_USER" in
    "${SPRING_DATASOURCE_USERNAME:-}" | "${SPRING_FLYWAY_USER:-}")
      die "SAMPLE_PG_PROVISION_USER is one of the metadata database's own logins — the sample loader needs its own" ;;
  esac
  provision_login "$SAMPLE_PG_PROVISION_USER" "$SAMPLE_PG_PROVISION_PASSWORD" loader

  # An installation that loaded the sample before the split loaded it as the administrator. Its database and its
  # read-only login have to become the loader's, or the next sample version could not be loaded over this one.
  found=$(DP_NAME="$SAMPLE_PG_DB" run "$PGDATABASE" <<'SQL'
\getenv name DP_NAME
\pset tuples_only on
SELECT 1 FROM pg_database WHERE datname = :'name';
SQL
  )
  if [ -n "$found" ]; then provision_owner "$SAMPLE_PG_DB" "$SAMPLE_PG_PROVISION_USER"; fi
  DP_LOADER="$SAMPLE_PG_PROVISION_USER" DP_READER="$SAMPLE_DB_USER" run "$PGDATABASE" <<'SQL'
\getenv loader DP_LOADER
\getenv reader DP_READER
SELECT format('GRANT %I TO %I WITH ADMIN OPTION', :'reader', :'loader')
 WHERE EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'reader') \gexec
SQL
}

case "${1:-metadata}" in
  metadata) provision_metadata ;;
  sample) provision_sample ;;
  *) die "'$1' is not something this step provisions — 'sample', or nothing for the metadata database" ;;
esac
