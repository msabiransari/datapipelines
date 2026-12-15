# Datapipelines Write Settlement Contract v1 (PostgreSQL)

This package installs and verifies the PostgreSQL writer-side settlement schema (`dp_settlement`,
`writer_contract_version = 1`) required before activating protected Business mutations.

## Checksum Verification

Verify the exact shipped SQL bytes before installation:

```bash
cd modules/application/src/main/resources/write-settlement/v1
sha256sum -c SHA256SUMS
```

## Prerequisites and Role Setup (S01 / S02a)

Install on the isolated PostgreSQL writer database only. Never install in the DP metadata database,
and never grant `dp_settlement_runtime` or writer logins access to the metadata database or to
user-authored SQL logins.

1. As a database administrator on the writer database, create:
   - A dedicated non-superuser migration owner role (for example `writer_migrator`) that owns the
     writer database or `dp_settlement` schema.
   - The non-privileged `NOLOGIN` group role `dp_settlement_runtime`:
     ```sql
     CREATE ROLE dp_settlement_runtime NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION NOBYPASSRLS;
     ```
   - A dedicated non-superuser writer runtime login (for example `writer_runtime`) with `CONNECT` on
     the writer database, granted `dp_settlement_runtime` and only its separate registered domain
     privileges:
     ```sql
     CREATE ROLE writer_runtime LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD '<managed-secret>';
     GRANT CONNECT ON DATABASE <writer_db> TO writer_runtime;
     GRANT dp_settlement_runtime TO writer_runtime;
     ```
   Grant `dp_settlement_runtime` to this login alone, without `ADMIN OPTION`, and do it before running
   `verify.sql`: verification refuses a missing or a second member.
2. Verify `writer_runtime` has no ownership of `dp_settlement` or its objects, no `CREATE` or
   `TEMPORARY` on the database/schema, no raw DML on `dp_settlement.receipts`, no elevated
   memberships, and no access to the DP metadata database.

## Installation and Verification

Run as the separate writer migration owner with managed connection settings (`PGHOST`, `PGPORT`,
`PGDATABASE`, `PGUSER`, `PGPASSWORD` or managed `.pgpass`; never pass passwords on argv):

```bash
psql -X -v ON_ERROR_STOP=1 -f install.sql
psql -X -v ON_ERROR_STOP=1 -f verify.sql
```

Both files are pure SQL with no `psql` metacommands and execute inside a single transaction.

## Operator Compatibility Probe

Run the offline packaged probe against the writer database as the dedicated runtime login:

```bash
DP_WRITER_JDBC_URL="jdbc:postgresql://<writer-host>:5432/<writer-db>" \
DP_WRITER_USER="<writer_runtime>" \
DP_WRITER_PASSWORD="<managed-secret>" \
  ./scripts/check-write-settlement.sh
```

Expected outcomes:
- Exit `0`: stdout `OK writer_contract_version=1`, empty stderr.
- Exit `1`: empty stdout, stderr `INCOMPATIBLE` (missing schema, version drift, modified or disabled routine/trigger/constraint, or any
  table, column, inherited, `PUBLIC` or default-privilege drift). Activation remains closed (`application.unavailable`).
- Exit `2`: empty stdout, stderr `UNAVAILABLE` (missing jar, missing/invalid environment settings, credentials embedded in URL, or unreachable database). Activation remains closed (`application.unavailable`).

## Recovery and Reversal

1. Close affected admissions in DP metadata before any schema or binary change.
2. Reconcile every admitted `decision_id` against the authoritative writer via `lookup` / `settle`
   until zero unsettled decisions remain.
3. Take matched checkpoints of both the metadata database and the writer database.
4. Keep `dp_settlement.receipts` intact; never drop or delete terminal receipts while decision IDs
   remain referenced. To restore after drift, reinstall only on a clean isolated database or restore
   a verified checkpoint, then re-run `verify.sql` and `scripts/check-write-settlement.sh` before
   reactivating traffic.

A reinstall gives the contract a new identity (`contract.installed_at`), so a server that had already
activated this writer keeps refusing it until the operator clears the old pin and activates again.
