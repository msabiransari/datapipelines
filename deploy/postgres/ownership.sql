-- Makes one login the owner of the database it is run in (#1236, #1292, docs/deployment.md §4.1.1): the database
-- itself, any existing schemas among `public`, `customer_auth`, and `business_auth`, and every table, view, sequence,
-- routine and type in them. Data is not touched, and the grants each object already carries stay. Repeatable: what the
-- login owns already is left alone.
--
-- REASSIGN OWNED would be one line and does not work here: PostgreSQL refuses it for the login that initialised the
-- cluster, which is exactly the login a pre-split installation ran as. Objects an extension created are the
-- extension's and are skipped.
--
-- Run as a database administrator, through provision-roles.sh, with one session setting:
--   dp.owner     the login that is to own the database; login.sql has made it
-- An administrator runs this in a database other logins can reach: nothing they left in it may stand in for a name below.
SET search_path = pg_catalog, pg_temp;

DO $ownership$
DECLARE
    new_owner constant text := current_setting('dp.owner');
    target    record;
BEGIN
    -- A superuser may give anything away. Anyone else may give away what is theirs, to a role they are in.
    IF NOT (SELECT rolsuper FROM pg_catalog.pg_roles WHERE rolname = current_user)
       AND NOT pg_catalog.pg_has_role(current_user, new_owner, 'MEMBER') THEN
        EXECUTE format('GRANT %I TO %I', new_owner, current_user);
    END IF;

    -- The database first: owning it is what lets a login own things in a schema it did not make.
    EXECUTE format('ALTER DATABASE %I OWNER TO %I', current_database(), new_owner);

    FOR target IN
        SELECT 1 AS step, 'SCHEMA' AS kind, quote_ident(n.nspname) AS name
          FROM pg_catalog.pg_namespace n
         WHERE n.nspname IN ('public', 'customer_auth', 'business_auth')
           -- The modern default owner of `public` IS "whoever owns the database".
           AND pg_catalog.pg_get_userbyid(n.nspowner) NOT IN (new_owner, 'pg_database_owner')
        UNION ALL
        SELECT 2, CASE c.relkind WHEN 'S' THEN 'SEQUENCE' WHEN 'v' THEN 'VIEW' WHEN 'm' THEN 'MATERIALIZED VIEW'
                                 WHEN 'f' THEN 'FOREIGN TABLE' ELSE 'TABLE' END,
               c.oid::regclass::text
          FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname IN ('public', 'customer_auth', 'business_auth') AND c.relkind IN ('r', 'p', 'v', 'm', 'f', 'S')
           AND pg_catalog.pg_get_userbyid(c.relowner) <> new_owner
           -- 'e' an extension's; 'a' and 'i' a column's own sequence, which follows its table.
           AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_depend d
                            WHERE d.classid = 'pg_catalog.pg_class'::regclass AND d.objid = c.oid
                              AND (d.deptype = 'e' OR (c.relkind = 'S' AND d.deptype IN ('a', 'i'))))
        UNION ALL
        SELECT 3, 'ROUTINE', p.oid::regprocedure::text
          FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
         WHERE n.nspname IN ('public', 'customer_auth', 'business_auth')
           AND pg_catalog.pg_get_userbyid(p.proowner) <> new_owner
           AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_depend d
                            WHERE d.classid = 'pg_catalog.pg_proc'::regclass AND d.objid = p.oid AND d.deptype = 'e')
        UNION ALL
        SELECT 4, 'TYPE', t.oid::regtype::text
          FROM pg_catalog.pg_type t JOIN pg_catalog.pg_namespace n ON n.oid = t.typnamespace
          LEFT JOIN pg_catalog.pg_class c ON c.oid = t.typrelid
         WHERE n.nspname IN ('public', 'customer_auth', 'business_auth')
           -- A table's row type and an array type follow what they belong to.
           AND (t.typtype IN ('e', 'd', 'r') OR c.relkind = 'c')
           AND pg_catalog.pg_get_userbyid(t.typowner) <> new_owner
           AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_depend d
                            WHERE d.classid = 'pg_catalog.pg_type'::regclass AND d.objid = t.oid AND d.deptype = 'e')
         ORDER BY 1, 3
    LOOP
        EXECUTE format('ALTER %s %s OWNER TO %I', target.kind, target.name, new_owner);
    END LOOP;
END
$ownership$;
