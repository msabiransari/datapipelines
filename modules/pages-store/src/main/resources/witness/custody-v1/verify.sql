-- DP Pages witness custody-v1 live verifier (PostgreSQL 16+, E-2 4-row invariant).
-- May be executed as the witness schema owner (DBA install/re-verify) or as a read-only check.
DO $verify$
DECLARE
    v_owner_oid oid;
    v_base_oid oid;
    v_base text;
    v_ext text;
    v_ext_oid oid;
    v_runtime_oid oid;
    v_operator_oid oid;
    v_meta record;
    v_actual_digests jsonb;
    v_base_count integer;
    v_bad integer;
    v_expected_tables text[] := ARRAY[
        'cutover', 'extension_meta', 'reconciliation_consumed',
        'reconciliation_pending', 'reconciliation_steps', 'recovery_reports'
    ];
    v_expected_runtime_fns text[] := ARRAY[
        'begin_reconciliation', 'consume_report', 'find_report',
        'live_operation', 'lookup_registered_migration_pin', 'operation_view',
        'pending_reconciliation', 'read_cutover', 'reconciled_release',
        'record_step', 'verify_extension_consistency'
    ];
    v_expected_operator_fns text[] := ARRAY[
        'append_registered_migration_pin', 'find_report', 'live_operation',
        'lookup_registered_migration_pin', 'operation_view', 'pending_reconciliation',
        'read_cutover', 'record_report', 'verify_extension_consistency'
    ];
    v_expected_all_fns text[] := ARRAY[
        'append_registered_migration_pin', 'begin_reconciliation', 'consume_report',
        'evaluate_workspace_hold', 'find_report', 'guard_immutable_cutover',
        'guard_post_cutover_release', 'is_current_report', 'live_operation',
        'lookup_registered_migration_pin', 'operation_view', 'pending_reconciliation',
        'read_cutover', 'reconciled_release', 'record_report',
        'record_step', 'verify_extension_consistency'
    ];
    v_actual_tables text[];
    v_actual_fns text[];
    v_actual_runtime_fns text[];
    v_actual_operator_fns text[];
    v_installation uuid;
    v_witness uuid;
    v_consistent boolean;
BEGIN
    IF pg_catalog.pg_is_in_recovery()
       OR pg_catalog.current_setting('synchronous_commit') <> 'on'
       OR pg_catalog.current_setting('fsync') <> 'on'
       OR pg_catalog.current_setting('full_page_writes') <> 'on'
       OR pg_catalog.current_setting('server_version_num')::integer < 160000 THEN
        RAISE EXCEPTION 'E-2: witness primary not durable PG 16+' USING ERRCODE = '55000';
    END IF;

    SELECT count(*), min(n.nspname)
      INTO v_base_count, v_base
      FROM pg_catalog.pg_namespace n
     WHERE EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relnamespace = n.oid AND c.relname = 'authority' AND c.relkind = 'r')
       AND EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relnamespace = n.oid AND c.relname = 'journal' AND c.relkind = 'r')
       AND EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relnamespace = n.oid AND c.relname = 'head' AND c.relkind = 'r');
    IF v_base_count <> 1 THEN
        RAISE EXCEPTION 'E-2: expected exactly one base witness schema' USING ERRCODE = '55000';
    END IF;

    SELECT oid, nspowner INTO STRICT v_base_oid, v_owner_oid
      FROM pg_catalog.pg_namespace WHERE nspname = v_base;
    v_ext := v_base || '_custody_v1';

    SELECT oid INTO v_ext_oid FROM pg_catalog.pg_namespace WHERE nspname = v_ext;
    IF v_ext_oid IS NULL THEN
        RAISE EXCEPTION 'E-2: extension schema % missing', v_ext USING ERRCODE = '55000';
    END IF;

    -- Row 1: Extension owner, objects, trigger, constraints, cutover singleton & routine digests.
    IF (SELECT nspowner FROM pg_catalog.pg_namespace WHERE oid = v_ext_oid) <> v_owner_oid THEN
        RAISE EXCEPTION 'E-2 Row 1: extension schema owner drift' USING ERRCODE = '55000';
    END IF;

    EXECUTE format('SELECT * FROM %I.extension_meta WHERE singleton', v_ext) INTO STRICT v_meta;
    IF v_meta.version <> 1 OR v_meta.base_schema <> v_base THEN
        RAISE EXCEPTION 'E-2 Row 1: extension_meta drift' USING ERRCODE = '55000';
    END IF;

    SELECT oid INTO STRICT v_runtime_oid FROM pg_catalog.pg_roles WHERE rolname = v_meta.runtime_role;
    SELECT oid INTO STRICT v_operator_oid FROM pg_catalog.pg_roles WHERE rolname = v_meta.operator_role;
    IF v_owner_oid IN (v_runtime_oid, v_operator_oid) OR v_runtime_oid = v_operator_oid THEN
        RAISE EXCEPTION 'E-2 Row 1: owner/runtime/operator not distinct' USING ERRCODE = '55000';
    END IF;

    SELECT array_agg(c.relname::text ORDER BY c.relname) INTO v_actual_tables
      FROM pg_catalog.pg_class c
     WHERE c.relnamespace = v_ext_oid AND c.relkind IN ('r', 'v', 'm', 'p');
    IF v_actual_tables IS DISTINCT FROM v_expected_tables THEN
        RAISE EXCEPTION 'E-2 Row 1: relation set drift' USING ERRCODE = '55000';
    END IF;

    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_class c
         WHERE c.relnamespace = v_ext_oid AND c.relkind = 'r' AND c.relowner <> v_owner_oid
    ) THEN
        RAISE EXCEPTION 'E-2 Row 1: relation owner drift' USING ERRCODE = '55000';
    END IF;

    SELECT array_agg(p.proname::text ORDER BY p.proname) INTO v_actual_fns
      FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ext_oid;
    IF v_actual_fns IS DISTINCT FROM v_expected_all_fns THEN
        RAISE EXCEPTION 'E-2 Row 1: routine set drift' USING ERRCODE = '55000';
    END IF;

    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_proc p
         WHERE p.pronamespace = v_ext_oid
           AND (p.proowner <> v_owner_oid
                OR NOT p.prosecdef
                OR p.proconfig IS NULL
                OR NOT EXISTS (SELECT 1 FROM unnest(p.proconfig) cfg WHERE cfg LIKE 'search_path=%pg_catalog%pg_temp%'))
    ) THEN
        RAISE EXCEPTION 'E-2 Row 1: routine definer/search_path drift' USING ERRCODE = '55000';
    END IF;

    -- Verify journal trigger is intact, enabled ('O'), BEFORE INSERT, owned by owner_oid via ext_nsp.guard_post_cutover_release.
    IF NOT EXISTS (
        SELECT 1
          FROM pg_catalog.pg_trigger t
          JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
          JOIN pg_catalog.pg_proc p ON p.oid = t.tgfoid
         WHERE c.relnamespace = v_base_oid
           AND c.relname = 'journal'
           AND t.tgname = 'trg_custody_v1_post_cutover_release'
           AND t.tgenabled = 'O'
           AND NOT t.tgisinternal
           AND (t.tgtype & 2) <> 0
           AND (t.tgtype & 4) <> 0
           AND p.pronamespace = v_ext_oid
           AND p.proname = 'guard_post_cutover_release'
           AND p.proowner = v_owner_oid
    ) THEN
        RAISE EXCEPTION 'E-2 Row 1: journal post-cutover release trigger missing or disabled' USING ERRCODE = '55000';
    END IF;

    -- Verify R2 UNIQUE(installation, operation_id) and FK(installation, evidence_id) -> R1 constraints exist.
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint con
          JOIN pg_catalog.pg_class c ON c.oid = con.conrelid
         WHERE c.relnamespace = v_ext_oid AND c.relname = 'reconciliation_pending'
           AND con.contype = 'u' AND con.conname = 'uq_reconciliation_pending_operation'
    ) OR NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint con
          JOIN pg_catalog.pg_class c ON c.oid = con.conrelid
         WHERE c.relnamespace = v_ext_oid AND c.relname = 'reconciliation_pending'
           AND con.contype = 'f' AND con.conname = 'fk_reconciliation_pending_report'
    ) THEN
        RAISE EXCEPTION 'E-2 Row 1: required R2 unique/FK constraint missing' USING ERRCODE = '55000';
    END IF;

    -- Verify cutover singleton exists.
    EXECUTE format('SELECT count(*) FROM %I.cutover', v_ext) INTO v_bad;
    IF v_bad <> 1 THEN
        RAISE EXCEPTION 'E-2 Row 1: cutover singleton missing' USING ERRCODE = '55000';
    END IF;

    -- Verify routine definition digests match recorded extension_meta.
    SELECT jsonb_object_agg(
        p.proname || '(' || pg_catalog.pg_get_function_identity_arguments(p.oid) || ')',
        encode(pg_catalog.sha256(convert_to(pg_catalog.pg_get_functiondef(p.oid), 'UTF8')), 'hex')
    ) INTO STRICT v_actual_digests
      FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ext_oid;
    IF v_actual_digests IS DISTINCT FROM v_meta.routine_digests THEN
        RAISE EXCEPTION 'E-2 Row 1: routine body digest drift' USING ERRCODE = '55000';
    END IF;

    -- Row 2: Operational logins strict attributes, zero memberships, exact ext_nsp USAGE/0-CREATE/0-table/0-col/exact-EXECUTE.
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_roles r
         WHERE r.oid IN (v_runtime_oid, v_operator_oid)
           AND (NOT r.rolcanlogin
                OR r.rolsuper OR r.rolcreatedb OR r.rolcreaterole OR r.rolreplication OR r.rolbypassrls
                OR EXISTS (SELECT 1 FROM pg_catalog.pg_auth_members m WHERE m.member = r.oid)
                OR NOT pg_catalog.has_schema_privilege(r.oid, v_ext_oid, 'USAGE')
                OR pg_catalog.has_schema_privilege(r.oid, v_ext_oid, 'CREATE'))
    ) THEN
        RAISE EXCEPTION 'E-2 Row 2: operational role attributes or schema privilege drift' USING ERRCODE = '55000';
    END IF;

    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_class c, (VALUES (v_runtime_oid), (v_operator_oid)) AS ops(oid)
         WHERE c.relnamespace = v_ext_oid AND c.relkind = 'r'
           AND (pg_catalog.has_table_privilege(ops.oid, c.oid, 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER')
                OR pg_catalog.has_any_column_privilege(ops.oid, c.oid, 'SELECT, INSERT, UPDATE, REFERENCES'))
    ) THEN
        RAISE EXCEPTION 'E-2 Row 2: operational role has direct table/column privilege' USING ERRCODE = '55000';
    END IF;

    SELECT array_agg(p.proname::text ORDER BY p.proname) INTO v_actual_runtime_fns
      FROM pg_catalog.pg_proc p
     WHERE p.pronamespace = v_ext_oid AND pg_catalog.has_function_privilege(v_runtime_oid, p.oid, 'EXECUTE');
    IF v_actual_runtime_fns IS DISTINCT FROM v_expected_runtime_fns THEN
        RAISE EXCEPTION 'E-2 Row 2: runtime EXECUTE set drift' USING ERRCODE = '55000';
    END IF;

    SELECT array_agg(p.proname::text ORDER BY p.proname) INTO v_actual_operator_fns
      FROM pg_catalog.pg_proc p
     WHERE p.pronamespace = v_ext_oid AND pg_catalog.has_function_privilege(v_operator_oid, p.oid, 'EXECUTE');
    IF v_actual_operator_fns IS DISTINCT FROM v_expected_operator_fns THEN
        RAISE EXCEPTION 'E-2 Row 2: operator EXECUTE set drift' USING ERRCODE = '55000';
    END IF;

    -- Row 3: Extension object & applicable default ACLs (nspacl, relacl, proacl, attacl, defacl in ext_nsp or (0, owner_oid)).
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_namespace n,
             LATERAL pg_catalog.aclexplode(coalesce(n.nspacl, pg_catalog.acldefault('n', n.nspowner))) a
         WHERE n.oid = v_ext_oid
           AND a.grantee <> v_owner_oid
           AND NOT (a.grantee IN (v_runtime_oid, v_operator_oid) AND a.privilege_type = 'USAGE' AND NOT a.is_grantable)
    ) THEN
        RAISE EXCEPTION 'E-2 Row 3: ext_nsp schema ACL drift' USING ERRCODE = '55000';
    END IF;

    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_class c,
             LATERAL pg_catalog.aclexplode(coalesce(c.relacl, pg_catalog.acldefault('r', c.relowner))) a
         WHERE c.relnamespace = v_ext_oid AND c.relkind = 'r'
           AND a.grantee <> v_owner_oid
    ) THEN
        RAISE EXCEPTION 'E-2 Row 3: ext_nsp relation ACL drift' USING ERRCODE = '55000';
    END IF;

    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_attribute att
          JOIN pg_catalog.pg_class c ON c.oid = att.attrelid
          CROSS JOIN LATERAL pg_catalog.aclexplode(att.attacl) a
         WHERE c.relnamespace = v_ext_oid AND c.relkind = 'r'
           AND att.attnum > 0 AND NOT att.attisdropped AND att.attacl IS NOT NULL
           AND a.grantee <> v_owner_oid
    ) THEN
        RAISE EXCEPTION 'E-2 Row 3: ext_nsp column attacl drift' USING ERRCODE = '55000';
    END IF;

    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_proc p,
             LATERAL pg_catalog.aclexplode(coalesce(p.proacl, pg_catalog.acldefault('f', p.proowner))) a
         WHERE p.pronamespace = v_ext_oid
           AND a.grantee <> v_owner_oid
           AND NOT (
               a.privilege_type = 'EXECUTE' AND NOT a.is_grantable AND (
                   (a.grantee = v_runtime_oid AND p.proname = ANY(v_expected_runtime_fns))
                   OR (a.grantee = v_operator_oid AND p.proname = ANY(v_expected_operator_fns))
               )
           )
    ) THEN
        RAISE EXCEPTION 'E-2 Row 3: ext_nsp routine ACL drift' USING ERRCODE = '55000';
    END IF;

    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_default_acl d,
             LATERAL pg_catalog.aclexplode(d.defaclacl) a
         WHERE (d.defaclnamespace = v_ext_oid OR (d.defaclnamespace = 0 AND d.defaclrole = v_owner_oid))
           AND a.grantee <> v_owner_oid
    ) THEN
        RAISE EXCEPTION 'E-2 Row 3: applicable default ACL drift' USING ERRCODE = '55000';
    END IF;

    -- Row 4: Unrelated non-superuser logins across transitive assumption closure A(L).
    IF EXISTS (
        WITH RECURSIVE unrelated AS (
            SELECT oid AS login_oid
              FROM pg_catalog.pg_roles
             WHERE rolcanlogin AND NOT rolsuper
               AND oid NOT IN (v_owner_oid, v_runtime_oid, v_operator_oid)
        ),
        assumed(login_oid, role_oid) AS (
            SELECT u.login_oid, r.oid
              FROM unrelated u
              JOIN pg_catalog.pg_roles r
                ON pg_catalog.pg_has_role(u.login_oid, r.oid, 'USAGE')
                OR pg_catalog.pg_has_role(u.login_oid, r.oid, 'SET')
            UNION
            SELECT a.login_oid, r.oid
              FROM assumed a
              JOIN pg_catalog.pg_roles r
                ON pg_catalog.pg_has_role(a.role_oid, r.oid, 'USAGE')
            UNION
            SELECT a.login_oid, r.oid
              FROM assumed a
              JOIN pg_catalog.pg_auth_members m ON m.member = a.role_oid AND m.admin_option
              JOIN pg_catalog.pg_roles r
                ON pg_catalog.pg_has_role(m.roleid, r.oid, 'USAGE')
                OR pg_catalog.pg_has_role(m.roleid, r.oid, 'SET')
        )
        SELECT 1
          FROM assumed a
          JOIN pg_catalog.pg_roles t ON t.oid = a.role_oid
         WHERE t.oid = v_owner_oid
            OR t.rolsuper
            OR pg_catalog.has_schema_privilege(t.oid, v_ext_oid, 'USAGE, CREATE')
            OR EXISTS (
                SELECT 1 FROM pg_catalog.pg_class c
                 WHERE c.relnamespace = v_ext_oid AND c.relkind = 'r'
                   AND (pg_catalog.has_table_privilege(t.oid, c.oid, 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER')
                        OR pg_catalog.has_any_column_privilege(t.oid, c.oid, 'SELECT, INSERT, UPDATE, REFERENCES'))
            )
            OR EXISTS (
                SELECT 1 FROM pg_catalog.pg_proc p
                 WHERE p.pronamespace = v_ext_oid
                   AND pg_catalog.has_function_privilege(t.oid, p.oid, 'EXECUTE')
            )
    ) THEN
        RAISE EXCEPTION 'E-2 Row 4: unrelated login assumes ext_nsp privilege' USING ERRCODE = '55000';
    END IF;

    -- Also verify E-12(ii) relational consistency at current head.
    EXECUTE format('SELECT installation, witness FROM %I.authority WHERE singleton', v_base)
       INTO STRICT v_installation, v_witness;
    EXECUTE format('SELECT %I.verify_extension_consistency($1, $2)', v_ext)
       INTO STRICT v_consistent USING v_installation, v_witness;
    IF NOT v_consistent THEN
        RAISE EXCEPTION 'E-12(ii): extension consistency check failed' USING ERRCODE = '55000';
    END IF;
END
$verify$;
