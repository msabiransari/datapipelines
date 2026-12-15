-- =============================================================================
-- Datapipelines Write Settlement Contract v1 — Verification Script
--
-- Pure SQL (no psql commands). Read-only catalog and privilege verification of
-- `dp_settlement` v1. Raises an exception on any missing object, version drift,
-- missing trigger/constraint, or privilege violation.
-- =============================================================================

DO $verify$
DECLARE
    v_schema_oid   OID;
    v_contract_cnt INTEGER;
    v_version      INTEGER;
    v_tables       TEXT[];
    v_routines     TEXT[];
    v_triggers     TEXT[];
    v_role         RECORD;
    v_bad_count    INTEGER;
BEGIN
    SELECT oid INTO v_schema_oid FROM pg_catalog.pg_namespace WHERE nspname = 'dp_settlement';
    IF v_schema_oid IS NULL THEN
        RAISE EXCEPTION 'dp_settlement verify failed: schema dp_settlement does not exist';
    END IF;

    SELECT rolcanlogin, rolsuper, rolcreatedb, rolcreaterole, rolbypassrls, rolreplication
      INTO v_role
      FROM pg_catalog.pg_roles
     WHERE rolname = 'dp_settlement_runtime';
    IF NOT FOUND OR v_role.rolcanlogin OR v_role.rolsuper OR v_role.rolcreatedb
        OR v_role.rolcreaterole OR v_role.rolbypassrls OR v_role.rolreplication THEN
        RAISE EXCEPTION 'dp_settlement verify failed: dp_settlement_runtime role posture invalid';
    END IF;

    SELECT pg_catalog.array_agg(c.relname::TEXT ORDER BY c.relname COLLATE "C")
      INTO v_tables
      FROM pg_catalog.pg_class c
     WHERE c.relnamespace = v_schema_oid
       AND c.relkind IN ('r', 'p', 'v', 'm', 'S', 'f');
    IF v_tables IS DISTINCT FROM ARRAY['contract', 'receipts'] THEN
        RAISE EXCEPTION 'dp_settlement verify failed: unexpected relations in dp_settlement: %', v_tables;
    END IF;

    SELECT pg_catalog.count(*), pg_catalog.min(writer_contract_version)
      INTO v_contract_cnt, v_version
      FROM dp_settlement.contract;
    IF v_contract_cnt <> 1 OR v_version <> 1 THEN
        RAISE EXCEPTION 'dp_settlement verify failed: expected singleton writer_contract_version=1';
    END IF;

    SELECT pg_catalog.array_agg(p.oid::regprocedure::TEXT ORDER BY p.oid::regprocedure::TEXT COLLATE "C")
      INTO v_routines
      FROM pg_catalog.pg_proc p
     WHERE p.pronamespace = v_schema_oid;
    IF v_routines IS DISTINCT FROM ARRAY[
        'dp_settlement.cancel(uuid,bytea)',
        'dp_settlement.claim(uuid,bytea)',
        'dp_settlement.enforce_contract_immutability()',
        'dp_settlement.enforce_immutability()',
        'dp_settlement.finish(uuid,bytea,text,uuid)',
        'dp_settlement.forbid_committed_claimed()',
        'dp_settlement.lookup(uuid,bytea)'
    ] THEN
        RAISE EXCEPTION 'dp_settlement verify failed: unexpected routines: %', v_routines;
    END IF;

    SELECT pg_catalog.count(*)
      INTO v_bad_count
      FROM pg_catalog.pg_proc p
     WHERE p.pronamespace = v_schema_oid
       AND (
           NOT (p.proconfig @> ARRAY['search_path=pg_catalog'])
           OR (p.proname IN ('claim', 'finish', 'cancel', 'lookup', 'forbid_committed_claimed') AND NOT p.prosecdef)
           OR (p.proname NOT IN ('claim', 'finish', 'cancel', 'lookup', 'forbid_committed_claimed') AND p.prosecdef)
       );
    IF v_bad_count <> 0 THEN
        RAISE EXCEPTION 'dp_settlement verify failed: routine security definer or search_path mismatch';
    END IF;

    SELECT pg_catalog.array_agg(
        (c.relname || '.' || t.tgname || ':' || t.tgdeferrable::TEXT || ':' || t.tginitdeferred::TEXT)
        ORDER BY c.relname COLLATE "C", t.tgname COLLATE "C"
    )
      INTO v_triggers
      FROM pg_catalog.pg_trigger t
      JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
     WHERE c.relnamespace = v_schema_oid
       AND NOT t.tgisinternal;
    IF v_triggers IS DISTINCT FROM ARRAY[
        'contract.trg_dp_settlement_contract_immutable:false:false',
        'receipts.trg_dp_settlement_enforce_immutability:false:false',
        'receipts.trg_dp_settlement_forbid_committed_claimed:true:true'
    ] THEN
        RAISE EXCEPTION 'dp_settlement verify failed: unexpected trigger definitions: %', v_triggers;
    END IF;

    IF pg_catalog.has_schema_privilege('public', 'dp_settlement', 'USAGE')
        OR pg_catalog.has_schema_privilege('public', 'dp_settlement', 'CREATE')
        OR pg_catalog.has_table_privilege('public', 'dp_settlement.contract', 'SELECT')
        OR pg_catalog.has_table_privilege('public', 'dp_settlement.receipts', 'SELECT')
        OR pg_catalog.has_function_privilege('public', 'dp_settlement.claim(uuid,bytea)', 'EXECUTE')
        OR pg_catalog.has_function_privilege('public', 'dp_settlement.finish(uuid,bytea,text,uuid)', 'EXECUTE')
        OR pg_catalog.has_function_privilege('public', 'dp_settlement.cancel(uuid,bytea)', 'EXECUTE')
        OR pg_catalog.has_function_privilege('public', 'dp_settlement.lookup(uuid,bytea)', 'EXECUTE') THEN
        RAISE EXCEPTION 'dp_settlement verify failed: PUBLIC holds privileges in dp_settlement';
    END IF;

    IF NOT pg_catalog.has_schema_privilege('dp_settlement_runtime', 'dp_settlement', 'USAGE')
        OR pg_catalog.has_schema_privilege('dp_settlement_runtime', 'dp_settlement', 'CREATE')
        OR NOT pg_catalog.has_table_privilege('dp_settlement_runtime', 'dp_settlement.contract', 'SELECT')
        OR pg_catalog.has_table_privilege('dp_settlement_runtime', 'dp_settlement.contract', 'INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER')
        OR pg_catalog.has_table_privilege('dp_settlement_runtime', 'dp_settlement.receipts', 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER')
        OR NOT pg_catalog.has_function_privilege('dp_settlement_runtime', 'dp_settlement.claim(uuid,bytea)', 'EXECUTE')
        OR NOT pg_catalog.has_function_privilege('dp_settlement_runtime', 'dp_settlement.finish(uuid,bytea,text,uuid)', 'EXECUTE')
        OR NOT pg_catalog.has_function_privilege('dp_settlement_runtime', 'dp_settlement.cancel(uuid,bytea)', 'EXECUTE')
        OR NOT pg_catalog.has_function_privilege('dp_settlement_runtime', 'dp_settlement.lookup(uuid,bytea)', 'EXECUTE')
        OR pg_catalog.has_function_privilege('dp_settlement_runtime', 'dp_settlement.forbid_committed_claimed()', 'EXECUTE')
        OR pg_catalog.has_function_privilege('dp_settlement_runtime', 'dp_settlement.enforce_immutability()', 'EXECUTE')
        OR pg_catalog.has_function_privilege('dp_settlement_runtime', 'dp_settlement.enforce_contract_immutability()', 'EXECUTE') THEN
        RAISE EXCEPTION 'dp_settlement verify failed: dp_settlement_runtime privilege matrix mismatch';
    END IF;
END
$verify$;
