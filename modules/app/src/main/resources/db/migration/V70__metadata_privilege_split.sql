-- =============================================================================
-- V70 — the application stops owning its own database (#1236, dp-auth)
--
-- Until here one login did both jobs: it ran these migrations and it served every request, so anything that could
-- run SQL as the application could also drop a table, disable a trigger or rewrite the migration history. From here
-- the login running this script OWNS the schema and signs in for migrations only; the application signs in as
-- ${runtimeRole}, which may read and write rows and nothing else.
--
-- The roles themselves are not made here: a migration owner does not need, and must not have, CREATEROLE. They come
-- from the provisioning step (docs/deployment.md §4.1.1), and the application refuses to start this script on an
-- installation where they are wrong (MetadataLoginGuard, docs/metadata-db.md §7.9).
--
-- `customer_auth` is the empty home of the customer sign-in tables that later migrations add.
--
-- A table a LATER migration creates needs no grant of its own to be usable: the default privileges below are this
-- login's, and cover what this login creates. A later table the application should NOT be able to write says so
-- itself, with a REVOKE after its CREATE.
--
-- What is refused to ${runtimeRole}, and why it is worth refusing: TRUNCATE (fires no row trigger, so it would
-- bypass the revision log), CREATE and TEMPORARY (a place to stage something), the migration history (forging a
-- migration's record), and everything that needs ownership — ALTER, DROP, disabling a trigger, re-granting.
--
-- Down path: docs/metadata-db.md §7.9.
-- =============================================================================

DO $split$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${runtimeRole}') THEN
        RAISE EXCEPTION 'the runtime login does not exist: run the role provisioning step first';
    END IF;
    IF '${runtimeRole}' = current_user THEN
        RAISE EXCEPTION 'the runtime login and the migration login are the same login';
    END IF;
END
$split$;

CREATE SCHEMA IF NOT EXISTS customer_auth;

-- Every object already here, one by one: GRANT ... ON ALL TABLES would reach the objects an extension put in the
-- schema, which are the extension's owner's to grant on and not ours.
DO $split$
DECLARE
    target record;
BEGIN
    EXECUTE pg_catalog.format('REVOKE CREATE, TEMPORARY ON DATABASE %I FROM PUBLIC', pg_catalog.current_database());
    EXECUTE pg_catalog.format('GRANT CONNECT ON DATABASE %I TO "${runtimeRole}"', pg_catalog.current_database());

    FOR target IN
        SELECT n.nspname AS schema_name, c.relname AS name, c.relkind = 'S' AS is_sequence
          FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname IN ('public', 'customer_auth') AND c.relkind IN ('r', 'p', 'v', 'm', 'f', 'S')
           AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_depend e
                            WHERE e.classid = 'pg_catalog.pg_class'::regclass AND e.objid = c.oid AND e.deptype = 'e')
    LOOP
        IF target.is_sequence THEN
            EXECUTE pg_catalog.format('REVOKE ALL ON SEQUENCE %I.%I FROM PUBLIC, "${runtimeRole}"', target.schema_name, target.name);
            EXECUTE pg_catalog.format('GRANT USAGE, SELECT ON SEQUENCE %I.%I TO "${runtimeRole}"', target.schema_name, target.name);
        ELSE
            EXECUTE pg_catalog.format('REVOKE ALL ON TABLE %I.%I FROM PUBLIC, "${runtimeRole}"', target.schema_name, target.name);
            -- Flyway's own table stays the migration login's alone.
            IF target.name <> 'flyway_schema_history' THEN
                EXECUTE pg_catalog.format(
                    'GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE %I.%I TO "${runtimeRole}"', target.schema_name, target.name);
            END IF;
        END IF;
    END LOOP;

    -- A trigger function needs no EXECUTE to fire, so the application loses nothing it uses.
    FOR target IN
        SELECT p.oid::regprocedure::text AS signature
          FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
         WHERE n.nspname IN ('public', 'customer_auth')
           AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_depend e
                            WHERE e.classid = 'pg_catalog.pg_proc'::regclass AND e.objid = p.oid AND e.deptype = 'e')
    LOOP
        EXECUTE 'REVOKE ALL ON ROUTINE ' || target.signature || ' FROM PUBLIC';
    END LOOP;
END
$split$;

REVOKE ALL ON SCHEMA public, customer_auth FROM PUBLIC, "${runtimeRole}";
GRANT USAGE ON SCHEMA public, customer_auth TO "${runtimeRole}";

-- What the login running this script creates from now on. PostgreSQL adds global defaults (no schema) and
-- per-schema defaults together, so inherited grants for PUBLIC or the runtime login are cleared in both places
-- before adding the restricted runtime defaults.
ALTER DEFAULT PRIVILEGES REVOKE ALL ON TABLES FROM PUBLIC, "${runtimeRole}";
ALTER DEFAULT PRIVILEGES REVOKE ALL ON SEQUENCES FROM PUBLIC, "${runtimeRole}";
ALTER DEFAULT PRIVILEGES REVOKE ALL ON ROUTINES FROM PUBLIC, "${runtimeRole}";
ALTER DEFAULT PRIVILEGES IN SCHEMA public, customer_auth REVOKE ALL ON TABLES FROM PUBLIC, "${runtimeRole}";
ALTER DEFAULT PRIVILEGES IN SCHEMA public, customer_auth REVOKE ALL ON SEQUENCES FROM PUBLIC, "${runtimeRole}";
ALTER DEFAULT PRIVILEGES IN SCHEMA public, customer_auth REVOKE ALL ON ROUTINES FROM PUBLIC, "${runtimeRole}";
ALTER DEFAULT PRIVILEGES IN SCHEMA public, customer_auth GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO "${runtimeRole}";
ALTER DEFAULT PRIVILEGES IN SCHEMA public, customer_auth GRANT USAGE, SELECT ON SEQUENCES TO "${runtimeRole}";
