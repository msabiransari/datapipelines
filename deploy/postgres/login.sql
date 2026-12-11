-- Makes one login exist with a password and exactly the abilities its job needs (#1236, docs/deployment.md §4.1.1).
-- Repeatable: run again, it changes nothing but the password, which it sets to the one it is given.
--
-- Run as a database administrator, through provision-roles.sh, with three session settings:
--   dp.login     the login's name
--   dp.password  its password
--   dp.kind      'application'  nothing beyond logging in (the runtime login and the migration login)
--                'loader'       may also create databases and roles (the sample-data loader)
-- An administrator runs this in a database other logins can reach: nothing they left in it may stand in for a name below.
SET search_path = pg_catalog, pg_temp;

DO $login$
DECLARE
    login     constant text := current_setting('dp.login');
    secret    constant text := current_setting('dp.password');
    is_loader constant boolean := current_setting('dp.kind') = 'loader';
    existing  pg_catalog.pg_roles%ROWTYPE;
    changes   text := '';
BEGIN
    IF login !~ '^[A-Za-z_][A-Za-z0-9_]{0,62}$' THEN
        RAISE EXCEPTION 'a login name must be a letter or underscore, then letters, digits or underscores, 63 at most';
    END IF;
    IF secret = '' THEN
        RAISE EXCEPTION 'login "%" was given no password', login;
    END IF;
    IF login IN (session_user, current_user) THEN
        RAISE EXCEPTION 'login "%" is the administrator running this step; the application needs a login of its own', login;
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = login) THEN
        EXECUTE format('CREATE ROLE %I', login);
    END IF;
    SELECT * INTO existing FROM pg_catalog.pg_roles WHERE rolname = login;

    -- Only what differs: a managed service's administrator may not even NAME an attribute it does not hold.
    IF existing.rolsuper       THEN changes := changes || ' NOSUPERUSER';   END IF;
    IF existing.rolreplication THEN changes := changes || ' NOREPLICATION'; END IF;
    IF existing.rolbypassrls   THEN changes := changes || ' NOBYPASSRLS';   END IF;
    IF existing.rolcreatedb <> is_loader THEN
        changes := changes || CASE WHEN is_loader THEN ' CREATEDB' ELSE ' NOCREATEDB' END;
    END IF;
    IF existing.rolcreaterole <> is_loader THEN
        changes := changes || CASE WHEN is_loader THEN ' CREATEROLE' ELSE ' NOCREATEROLE' END;
    END IF;
    BEGIN
        EXECUTE format('ALTER ROLE %I LOGIN%s PASSWORD %L', login, changes, secret);
    EXCEPTION WHEN OTHERS THEN
        -- Never the original error: the server logs it with the statement that failed, and that one holds the password.
        RAISE EXCEPTION 'login "%" could not be set up (SQLSTATE %)', login, SQLSTATE;
    END;
END
$login$;
