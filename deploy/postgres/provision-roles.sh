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

# Run on the custodian host, where the protected record survives participant restores.
if [ "${1:-}" = pages-enrollment-reader ]; then
  [ "$#" -eq 1 ] || die "unexpected enrollment reader arguments"
  export DP_PAGES_ENROLLMENT_READER_USER=${DP_PAGES_ENROLLMENT_READER_USER-dp_pages_enrollment_reader}
  exec bash -c '
    set -eu
    source "$1/../pages/custody.sh"
    exec java -cp "${DP_PAGES_STORE_HOME:?set the installed operator distribution}/lib/*" \
      co.datapipelines.pages.store.EnrollmentReaderAdmin
  ' pages-enrollment-reader "$here"
fi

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

validate_sample_inputs() {
  for key in SPRING_DATASOURCE_USERNAME SPRING_FLYWAY_USER SAMPLE_PG_PROVISION_USER SAMPLE_PG_PROVISION_PASSWORD SAMPLE_PG_DB SAMPLE_DB_USER; do
    need "$key"
  done
  case "$SAMPLE_PG_PROVISION_USER" in
    "$SPRING_DATASOURCE_USERNAME" | "$SPRING_FLYWAY_USER" | "$PGUSER")
      die "SAMPLE_PG_PROVISION_USER is a protected metadata or administrator login — the sample loader needs its own" ;;
  esac
  case "$SAMPLE_DB_USER" in
    "$SPRING_DATASOURCE_USERNAME" | "$SPRING_FLYWAY_USER" | "$PGUSER")
      die "SAMPLE_DB_USER is a protected metadata or administrator login — the sample reader needs its own" ;;
  esac
  [ "$SAMPLE_PG_PROVISION_USER" != "$SAMPLE_DB_USER" ] ||
    die "SAMPLE_PG_PROVISION_USER and SAMPLE_DB_USER are the same login — they must be two"
  [ "$SAMPLE_PG_DB" != "$PGDATABASE" ] ||
    die "SAMPLE_PG_DB is the metadata database (PGDATABASE) — the sample data needs a database of its own"

  # Read-only catalog check before the first CREATE/ALTER/GRANT: rejects protected identities,
  # transitive role memberships, elevated reader attributes and a metadata-owned target database.
  DP_LOADER="$SAMPLE_PG_PROVISION_USER" DP_READER="$SAMPLE_DB_USER" \
  DP_RUNTIME="$SPRING_DATASOURCE_USERNAME" DP_MIGRATOR="$SPRING_FLYWAY_USER" \
  DP_SAMPLE_DB="$SAMPLE_PG_DB" run "$PGDATABASE" <<'SQL'
\getenv dp_loader DP_LOADER
\getenv dp_reader DP_READER
\getenv dp_runtime DP_RUNTIME
\getenv dp_migrator DP_MIGRATOR
\getenv dp_sample_db DP_SAMPLE_DB
SELECT set_config('dp.loader', :'dp_loader', false),
       set_config('dp.reader', :'dp_reader', false),
       set_config('dp.runtime', :'dp_runtime', false),
       set_config('dp.migrator', :'dp_migrator', false),
       set_config('dp.sample_db', :'dp_sample_db', false) \g /dev/null
DO $sample_check$
DECLARE
    loader    constant text := current_setting('dp.loader');
    reader    constant text := current_setting('dp.reader');
    runtime   constant text := current_setting('dp.runtime');
    migrator  constant text := current_setting('dp.migrator');
    sample_db constant text := current_setting('dp.sample_db');
    existing  pg_catalog.pg_roles%ROWTYPE;
    db_owner  text;
BEGIN
    IF loader IN (runtime, migrator, current_user, session_user) THEN
        RAISE EXCEPTION 'SAMPLE_PG_PROVISION_USER is a protected metadata or administrator login';
    END IF;
    IF reader IN (runtime, migrator, current_user, session_user) THEN
        RAISE EXCEPTION 'SAMPLE_DB_USER is a protected metadata or administrator login';
    END IF;
    IF loader = reader THEN
        RAISE EXCEPTION 'SAMPLE_PG_PROVISION_USER and SAMPLE_DB_USER must be different logins';
    END IF;
    IF sample_db = current_database() THEN
        RAISE EXCEPTION 'SAMPLE_PG_DB is the metadata database';
    END IF;

    SELECT pg_catalog.pg_get_userbyid(d.datdba) INTO db_owner
      FROM pg_catalog.pg_database d
     WHERE d.datname = sample_db;
    IF FOUND AND db_owner IN (runtime, migrator) THEN
        RAISE EXCEPTION 'SAMPLE_PG_DB is owned by a metadata login and cannot be handed to the sample loader';
    END IF;

    SELECT * INTO existing FROM pg_catalog.pg_roles WHERE rolname = loader;
    IF FOUND AND EXISTS (
        SELECT 1 FROM pg_catalog.pg_roles p
         WHERE p.rolname IN (runtime, migrator, current_user, session_user)
           AND pg_catalog.pg_has_role(existing.oid, p.oid, 'MEMBER')
    ) THEN
        RAISE EXCEPTION 'SAMPLE_PG_PROVISION_USER is a member of a protected metadata or administrator login';
    END IF;

    SELECT * INTO existing FROM pg_catalog.pg_roles WHERE rolname = reader;
    IF FOUND THEN
        IF existing.rolsuper OR existing.rolcreatedb OR existing.rolcreaterole
           OR existing.rolreplication OR existing.rolbypassrls THEN
            RAISE EXCEPTION 'SAMPLE_DB_USER holds an elevated role attribute and cannot be granted to the sample loader';
        END IF;
        IF EXISTS (
            SELECT 1 FROM pg_catalog.pg_roles p
             WHERE p.rolname IN (runtime, migrator, current_user, session_user)
               AND pg_catalog.pg_has_role(existing.oid, p.oid, 'MEMBER')
        ) THEN
            RAISE EXCEPTION 'SAMPLE_DB_USER is a member of a protected metadata or administrator login';
        END IF;
    END IF;
END
$sample_check$;
SQL
}

provision_sample() {
  validate_sample_inputs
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
