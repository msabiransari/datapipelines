# The harness's own business database and login (#1236): a datasource may not reach the metadata
# database, so the pipelines run against another database on the same server.
# Sourced by the harnesses: expects PG (the Postgres container) and sets BUSINESS_PASSWORD.
BUSINESS_DB=mi_business
BUSINESS_USER=mi_business
BUSINESS_PASSWORD="mi-business-$(date +%s)"

psql_business_admin() {
  docker exec "$PG" sh -c 'psql -v ON_ERROR_STOP=1 -q -U "$POSTGRES_USER" -d "$0" -tAc "$1"' "$1" "$2"
}

create_business_database() {
  psql_business_admin datapipelines "CREATE ROLE $BUSINESS_USER LOGIN PASSWORD '$BUSINESS_PASSWORD'"
  psql_business_admin datapipelines "CREATE DATABASE $BUSINESS_DB OWNER $BUSINESS_USER"
  echo "business database $BUSINESS_DB ready, owned by $BUSINESS_USER"
}
