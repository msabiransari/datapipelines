package co.datapipelines.application.admission

/**
 * Catalog queries and exact expected rows of the packaged v1 settlement contract (#1285 §A.3).
 *
 * `write-settlement/v1/verify.sql` embeds the SAME query texts and expected rows; `WriteSettlementPackageTest`
 * fails when either side changes alone. Every query returns one text column in byte order.
 */
internal object WriterSettlementCatalog {
    const val SET_SEARCH_PATH_SQL = "SELECT pg_catalog.set_config('search_path', 'pg_catalog', true)"

    const val SCHEMA_EXISTS_SQL =
        "SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = 'dp_settlement')::text"

    const val REPLICATION_ROLE_SQL = "SELECT pg_catalog.current_setting('session_replication_role')"

    const val VERSION_AND_IDENTITY_SQL =
        """
        SELECT (SELECT pg_catalog.count(*) FROM dp_settlement.contract) AS cnt,
               c.writer_contract_version,
               c.installed_at,
               pg_catalog.current_database() AS db_name,
               d.oid AS db_oid
          FROM dp_settlement.contract c
          JOIN pg_catalog.pg_database d ON d.datname = pg_catalog.current_database()
         LIMIT 1
        """

    /** The session must BE the sole login holding the runtime group: no `SET ROLE`, no second login. */
    const val RUNTIME_SESSION_SQL =
        """
        SELECT (current_user = session_user AND EXISTS (
                   SELECT 1
                     FROM pg_catalog.pg_auth_members m
                     JOIN pg_catalog.pg_roles g ON g.oid = m.roleid
                     JOIN pg_catalog.pg_roles r ON r.oid = m.member
                    WHERE g.rolname = 'dp_settlement_runtime' AND r.rolname = current_user
               ))::text
        """

    const val RELATIONS_SQL =
        """
        SELECT c.relname::text || ':' || c.relkind::text || ':' || c.relpersistence::text || ':' || c.relrowsecurity::text || ':' ||
               c.relforcerowsecurity::text || ':' || c.relhasrules::text || ':' ||
               EXISTS (SELECT 1 FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)::text
          FROM pg_catalog.pg_class c
          JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname = 'dp_settlement'
         ORDER BY c.relname COLLATE "C"
        """

    /** Anything in the schema besides the two tables, their indexes and the routines. */
    const val EXTRA_OBJECTS_SQL =
        """
        SELECT extra.kind || ':' || extra.name
          FROM pg_catalog.pg_namespace n
          JOIN (
                SELECT 'type' AS kind, t.typname::text AS name, t.typnamespace AS namespace_oid
                  FROM pg_catalog.pg_type t
                 WHERE t.typrelid = 0
                   AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_type e WHERE e.typarray = t.oid AND e.typrelid <> 0)
                UNION ALL
                SELECT 'operator', o.oprname::text, o.oprnamespace FROM pg_catalog.pg_operator o
                UNION ALL
                SELECT 'operator_class', o.opcname::text, o.opcnamespace FROM pg_catalog.pg_opclass o
                UNION ALL
                SELECT 'operator_family', o.opfname::text, o.opfnamespace FROM pg_catalog.pg_opfamily o
                UNION ALL
                SELECT 'collation', o.collname::text, o.collnamespace FROM pg_catalog.pg_collation o
                UNION ALL
                SELECT 'conversion', o.conname::text, o.connamespace FROM pg_catalog.pg_conversion o
                UNION ALL
                SELECT 'statistics', o.stxname::text, o.stxnamespace FROM pg_catalog.pg_statistic_ext o
               ) extra ON extra.namespace_oid = n.oid
         WHERE n.nspname = 'dp_settlement'
         ORDER BY 1
        """

    const val COLUMNS_SQL =
        """
        SELECT c.relname::text || '.' || a.attname::text || ':' || pg_catalog.format_type(a.atttypid, a.atttypmod) || ':' ||
               a.attnotnull::text || ':' || a.attidentity::text || ':' || a.attgenerated::text || ':' ||
               COALESCE(pg_catalog.pg_get_expr(d.adbin, d.adrelid), '') || ':' || (a.attacl IS NULL)::text
          FROM pg_catalog.pg_attribute a
          JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
          JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
          LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
         WHERE n.nspname = 'dp_settlement' AND c.relkind = 'r'
           AND a.attnum > 0 AND NOT a.attisdropped
         ORDER BY c.relname COLLATE "C", a.attname COLLATE "C"
        """

    /** PostgreSQL 18 also catalogs NOT NULL as `contype = 'n'`; [COLUMNS_SQL] covers that on every version. */
    const val CONSTRAINTS_SQL =
        """
        SELECT rel.relname::text || '.' || con.conname::text || ':' || con.contype::text || ':' || con.convalidated::text || ':' ||
               con.condeferrable::text || ':' || con.condeferred::text || ':' || pg_catalog.pg_get_constraintdef(con.oid)
          FROM pg_catalog.pg_constraint con
          JOIN pg_catalog.pg_class rel ON rel.oid = con.conrelid
          JOIN pg_catalog.pg_namespace n ON n.oid = rel.relnamespace
         WHERE n.nspname = 'dp_settlement' AND con.contype <> 'n'
         ORDER BY rel.relname COLLATE "C", con.conname COLLATE "C"
        """

    const val TRIGGERS_SQL =
        """
        SELECT rel.relname::text || '.' || t.tgname::text || ':' || t.tgdeferrable::text || ':' || t.tginitdeferred::text || ':' ||
               t.tgenabled::text || ':' || pg_catalog.pg_get_triggerdef(t.oid, false)
          FROM pg_catalog.pg_trigger t
          JOIN pg_catalog.pg_class rel ON rel.oid = t.tgrelid
          JOIN pg_catalog.pg_namespace n ON n.oid = rel.relnamespace
         WHERE n.nspname = 'dp_settlement' AND NOT t.tgisinternal
         ORDER BY rel.relname COLLATE "C", t.tgname COLLATE "C"
        """

    const val ROUTINES_SQL =
        """
        SELECT p.oid::regprocedure::text || ':' || l.lanname::text || ':' || pg_catalog.pg_get_function_result(p.oid) || ':' ||
               p.prokind::text || ':' || p.prosecdef::text || ':' || p.provolatile::text || ':' || p.proisstrict::text || ':' ||
               COALESCE(p.proconfig::text, '')
          FROM pg_catalog.pg_proc p
          JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
          JOIN pg_catalog.pg_language l ON l.oid = p.prolang
         WHERE n.nspname = 'dp_settlement'
         ORDER BY p.oid::regprocedure::text COLLATE "C"
        """

    const val ROUTINE_BODIES_SQL =
        """
        SELECT p.proname::text || ':' || pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(
                   pg_catalog.btrim(pg_catalog.regexp_replace(p.prosrc, E'\r\n', E'\n', 'g'), E' \t\r\n'), 'UTF8')), 'hex')
          FROM pg_catalog.pg_proc p
          JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
         WHERE n.nspname = 'dp_settlement'
         ORDER BY p.proname COLLATE "C"
        """

    /**
     * Every way the runtime login's effective rights differ from v1, following direct, inherited, column-level,
     * `PUBLIC` and default grants. `identity` is the login, the runtime group and every role either one holds.
     */
    const val RUNTIME_RIGHTS_SQL =
        """
        WITH RECURSIVE
        settlement AS (
            SELECT n.oid, n.nspowner FROM pg_catalog.pg_namespace n WHERE n.nspname = 'dp_settlement'
        ),
        runtime_group AS (
            SELECT r.oid FROM pg_catalog.pg_roles r WHERE r.rolname = 'dp_settlement_runtime'
        ),
        members(oid) AS (
            SELECT m.member FROM pg_catalog.pg_auth_members m JOIN runtime_group g ON g.oid = m.roleid
            UNION
            SELECT m.member FROM pg_catalog.pg_auth_members m JOIN members x ON x.oid = m.roleid
        ),
        held(oid, admin) AS (
            SELECT m.roleid, m.admin_option FROM pg_catalog.pg_auth_members m JOIN members x ON x.oid = m.member
            UNION
            SELECT m.roleid, m.admin_option FROM pg_catalog.pg_auth_members m JOIN held h ON h.oid = m.member
        ),
        identity(oid) AS (
            SELECT oid FROM members UNION SELECT oid FROM held UNION SELECT oid FROM runtime_group
        ),
        runtime(oid) AS (
            SELECT oid FROM members UNION SELECT oid FROM runtime_group
        ),
        owners(oid) AS (
            SELECT nspowner FROM settlement
            UNION
            SELECT c.relowner FROM pg_catalog.pg_class c JOIN settlement s ON s.oid = c.relnamespace
            UNION
            SELECT p.proowner FROM pg_catalog.pg_proc p JOIN settlement s ON s.oid = p.pronamespace
        ),
        tables AS (
            SELECT c.oid, c.relname, c.relacl FROM pg_catalog.pg_class c JOIN settlement s ON s.oid = c.relnamespace WHERE c.relkind = 'r'
        ),
        routines AS (
            SELECT p.oid, p.proname, p.proacl, p.proname IN ('claim', 'finish', 'cancel', 'lookup') AS callable
              FROM pg_catalog.pg_proc p JOIN settlement s ON s.oid = p.pronamespace
        ),
        problems(problem) AS (
            SELECT 'runtime_group_invalid'
             WHERE NOT EXISTS (
                       SELECT 1 FROM pg_catalog.pg_roles r JOIN runtime_group g ON g.oid = r.oid WHERE NOT r.rolcanlogin
                   )
            UNION ALL
            SELECT 'runtime_member_count:' || (SELECT pg_catalog.count(*) FROM members)::text
             WHERE (SELECT pg_catalog.count(*) FROM members) <> 1
            UNION ALL
            SELECT 'runtime_member_posture:' || r.rolname::text
              FROM pg_catalog.pg_roles r JOIN members x ON x.oid = r.oid
             WHERE NOT r.rolcanlogin OR NOT r.rolinherit
            UNION ALL
            SELECT 'elevated_role:' || r.rolname::text
              FROM pg_catalog.pg_roles r JOIN identity i ON i.oid = r.oid
             WHERE r.rolsuper OR r.rolcreatedb OR r.rolcreaterole OR r.rolbypassrls OR r.rolreplication
                OR pg_catalog.starts_with(r.rolname::text, 'pg_')
            UNION ALL
            SELECT 'admin_option_held' WHERE EXISTS (SELECT 1 FROM held h WHERE h.admin)
            UNION ALL
            SELECT 'owns_settlement_object:' || r.rolname::text
              FROM pg_catalog.pg_roles r JOIN identity i ON i.oid = r.oid JOIN owners o ON o.oid = r.oid
            UNION ALL
            SELECT 'database_create:' || r.rolname::text
              FROM pg_catalog.pg_roles r JOIN identity i ON i.oid = r.oid
             WHERE pg_catalog.has_database_privilege(r.oid, pg_catalog.current_database()::text, 'CREATE')
            UNION ALL
            SELECT 'schema_create:' || r.rolname::text || ':' || n.nspname::text
              FROM pg_catalog.pg_roles r JOIN identity i ON i.oid = r.oid CROSS JOIN pg_catalog.pg_namespace n
             WHERE n.nspname::text !~ '^pg_(temp|toast_temp)'
               AND pg_catalog.has_schema_privilege(r.oid, n.oid, 'CREATE')
            UNION ALL
            SELECT 'public_schema_right' FROM settlement s
             WHERE pg_catalog.has_schema_privilege('public'::name, s.oid, 'USAGE, CREATE')
            UNION ALL
            SELECT 'public_table_right:' || t.relname::text FROM tables t
             WHERE pg_catalog.has_table_privilege(
                       'public'::name, t.oid, 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER')
                OR pg_catalog.has_any_column_privilege('public'::name, t.oid, 'SELECT, INSERT, UPDATE, REFERENCES')
            UNION ALL
            SELECT 'public_routine_right:' || f.proname::text FROM routines f
             WHERE pg_catalog.has_function_privilege('public'::name, f.oid, 'EXECUTE')
            UNION ALL
            SELECT 'missing_schema_usage' FROM runtime r CROSS JOIN settlement s
             WHERE NOT pg_catalog.has_schema_privilege(r.oid, s.oid, 'USAGE')
            UNION ALL
            SELECT 'missing_contract_select' FROM runtime r CROSS JOIN tables t
             WHERE t.relname = 'contract' AND NOT pg_catalog.has_table_privilege(r.oid, t.oid, 'SELECT')
            UNION ALL
            SELECT 'contract_write_right' FROM identity i CROSS JOIN tables t
             WHERE t.relname = 'contract'
               AND (pg_catalog.has_table_privilege(i.oid, t.oid, 'INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER')
                    OR pg_catalog.has_any_column_privilege(i.oid, t.oid, 'INSERT, UPDATE, REFERENCES'))
            UNION ALL
            SELECT 'raw_receipts_right' FROM identity i CROSS JOIN tables t
             WHERE t.relname = 'receipts'
               AND (pg_catalog.has_table_privilege(i.oid, t.oid, 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER')
                    OR pg_catalog.has_any_column_privilege(i.oid, t.oid, 'SELECT, INSERT, UPDATE, REFERENCES'))
            UNION ALL
            SELECT 'unexpected_table_acl:' || t.relname::text || ':' || a.privilege_type
              FROM tables t CROSS JOIN LATERAL pg_catalog.aclexplode(t.relacl) a
             WHERE (a.grantee = 0 OR a.grantee IN (SELECT oid FROM identity))
               AND (a.is_grantable OR a.grantee = 0 OR t.relname <> 'contract' OR a.privilege_type <> 'SELECT')
            UNION ALL
            SELECT 'missing_execute:' || f.proname::text FROM runtime r CROSS JOIN routines f
             WHERE f.callable AND NOT pg_catalog.has_function_privilege(r.oid, f.oid, 'EXECUTE')
            UNION ALL
            SELECT 'unexpected_execute:' || f.proname::text FROM identity i CROSS JOIN routines f
             WHERE NOT f.callable AND pg_catalog.has_function_privilege(i.oid, f.oid, 'EXECUTE')
            UNION ALL
            SELECT 'grantable_execute:' || f.proname::text
              FROM routines f CROSS JOIN LATERAL pg_catalog.aclexplode(f.proacl) a
             WHERE a.is_grantable AND a.grantee IN (SELECT oid FROM identity)
            UNION ALL
            SELECT 'default_acl:' || d.defaclobjtype::text || ':' || a.privilege_type
              FROM pg_catalog.pg_default_acl d CROSS JOIN LATERAL pg_catalog.aclexplode(d.defaclacl) a
             WHERE d.defaclnamespace IN (0, (SELECT oid FROM settlement))
               AND (a.grantee IN (SELECT oid FROM identity)
                    OR (a.grantee = 0 AND (d.defaclnamespace <> 0 OR d.defaclrole IN (SELECT oid FROM owners))))
        )
        SELECT problem FROM problems ORDER BY problem COLLATE "C"
        """

    val EXPECTED_RELATIONS =
        listOf(
            "contract:r:p:false:false:false:false",
            "contract_pkey:i:p:false:false:false:false",
            "receipts:r:p:false:false:false:false",
            "receipts_pkey:i:p:false:false:false:false",
        )

    val EXPECTED_COLUMNS =
        listOf(
            "contract.installed_at:timestamp with time zone:true:::now():true",
            "contract.writer_contract_version:integer:true::::true",
            "receipts.command_digest:bytea:true::::true",
            "receipts.created_at:timestamp with time zone:true:::now():true",
            "receipts.decision_id:uuid:true::::true",
            "receipts.outcome:text:true::::true",
            "receipts.receipt_ref:uuid:false::::true",
            "receipts.updated_at:timestamp with time zone:true:::now():true",
        )

    val EXPECTED_CONSTRAINTS =
        listOf(
            "contract.chk_dp_settlement_contract_version:c:true:false:false:CHECK ((writer_contract_version = 1))",
            "contract.contract_pkey:p:true:false:false:PRIMARY KEY (writer_contract_version)",
            "receipts.chk_dp_settlement_receipts_digest_len:c:true:false:false:CHECK ((octet_length(command_digest) = 32))",
            "receipts.chk_dp_settlement_receipts_outcome:c:true:false:false:CHECK ((outcome = ANY " +
                "(ARRAY['claimed'::text, 'committed'::text, 'refused'::text, 'cancelled'::text])))",
            "receipts.chk_dp_settlement_receipts_ref:c:true:false:false:CHECK ((((outcome = ANY " +
                "(ARRAY['committed'::text, 'refused'::text])) AND (receipt_ref IS NOT NULL)) OR ((outcome = ANY " +
                "(ARRAY['claimed'::text, 'cancelled'::text])) AND (receipt_ref IS NULL))))",
            "receipts.receipts_pkey:p:true:false:false:PRIMARY KEY (decision_id)",
            "receipts.trg_dp_settlement_forbid_committed_claimed:t:true:true:true:TRIGGER DEFERRABLE INITIALLY DEFERRED",
        )

    val EXPECTED_TRIGGERS =
        listOf(
            "contract.trg_dp_settlement_contract_immutable:false:false:O:CREATE TRIGGER " +
                "trg_dp_settlement_contract_immutable BEFORE INSERT OR DELETE OR UPDATE ON " +
                "dp_settlement.contract FOR EACH ROW EXECUTE FUNCTION " +
                "dp_settlement.enforce_contract_immutability()",
            "receipts.trg_dp_settlement_enforce_immutability:false:false:O:CREATE TRIGGER " +
                "trg_dp_settlement_enforce_immutability BEFORE DELETE OR UPDATE ON dp_settlement.receipts FOR " +
                "EACH ROW EXECUTE FUNCTION dp_settlement.enforce_immutability()",
            "receipts.trg_dp_settlement_forbid_committed_claimed:true:true:O:CREATE CONSTRAINT TRIGGER " +
                "trg_dp_settlement_forbid_committed_claimed AFTER INSERT OR UPDATE ON dp_settlement.receipts " +
                "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION " +
                "dp_settlement.forbid_committed_claimed()",
        )

    val EXPECTED_ROUTINES =
        listOf(
            "dp_settlement.cancel(uuid,bytea):plpgsql:TABLE(status text, outcome text, receipt_ref " +
                "uuid):f:true:v:false:{search_path=pg_catalog}",
            "dp_settlement.claim(uuid,bytea):plpgsql:TABLE(status text, outcome text, receipt_ref " +
                "uuid):f:true:v:false:{search_path=pg_catalog}",
            "dp_settlement.enforce_contract_immutability():plpgsql:trigger:f:false:v:false:{search_path=pg_catalog}",
            "dp_settlement.enforce_immutability():plpgsql:trigger:f:false:v:false:{search_path=pg_catalog}",
            "dp_settlement.finish(uuid,bytea,text,uuid):plpgsql:TABLE(outcome text, receipt_ref " +
                "uuid):f:true:v:false:{search_path=pg_catalog}",
            "dp_settlement.forbid_committed_claimed():plpgsql:trigger:f:true:v:false:{search_path=pg_catalog}",
            "dp_settlement.lookup(uuid,bytea):plpgsql:TABLE(status text, outcome text, receipt_ref " +
                "uuid):f:true:v:false:{search_path=pg_catalog}",
        )
}
