-- DP Pages witness custody-v1 additive extension (PostgreSQL 16+).
-- Run as the base witness schema owner via:
--   psql -X -w -v ON_ERROR_STOP=1 --single-transaction -d service=pages_witness_dba -f install.sql -f verify.sql
-- Leaves every table, routine, grant and membership in the base witness schema untouched.
DO $install$
DECLARE
    v_owner_oid oid;
    v_base_oid oid;
    v_base text;
    v_ext text;
    v_ext_oid oid;
    v_runtime text;
    v_operator text;
    v_installation uuid;
    v_cutover_seq bigint;
    v_cutover_dig bytea;
    v_digests jsonb;
    v_base_count integer;
BEGIN
    IF pg_catalog.pg_is_in_recovery()
       OR pg_catalog.current_setting('synchronous_commit') <> 'on'
       OR pg_catalog.current_setting('fsync') <> 'on'
       OR pg_catalog.current_setting('full_page_writes') <> 'on'
       OR pg_catalog.current_setting('server_version_num')::integer < 160000 THEN
        RAISE EXCEPTION 'witness primary is not durable PostgreSQL 16+' USING ERRCODE = '55000';
    END IF;

    PERFORM pg_catalog.pg_advisory_xact_lock(7301350, 1);

    SELECT oid INTO STRICT v_owner_oid FROM pg_catalog.pg_roles WHERE rolname = CURRENT_USER;

    SELECT count(*), min(n.nspname)
      INTO v_base_count, v_base
      FROM pg_catalog.pg_namespace n
     WHERE n.nspowner = v_owner_oid
       AND EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relnamespace = n.oid AND c.relname = 'authority' AND c.relkind = 'r')
       AND EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relnamespace = n.oid AND c.relname = 'journal' AND c.relkind = 'r')
       AND EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relnamespace = n.oid AND c.relname = 'head' AND c.relkind = 'r');
    IF v_base_count <> 1 THEN
        RAISE EXCEPTION 'expected exactly one base witness schema owned by %', CURRENT_USER USING ERRCODE = '55000';
    END IF;

    SELECT oid INTO STRICT v_base_oid FROM pg_catalog.pg_namespace WHERE nspname = v_base;
    v_ext := v_base || '_custody_v1';

    SELECT r.rolname INTO STRICT v_runtime
      FROM pg_catalog.pg_proc p
      JOIN pg_catalog.pg_roles r ON pg_catalog.has_function_privilege(r.oid, p.oid, 'EXECUTE')
     WHERE p.pronamespace = v_base_oid
       AND p.proname = 'normal_transition'
       AND r.oid <> v_owner_oid
       AND NOT r.rolsuper;

    SELECT r.rolname INTO STRICT v_operator
      FROM pg_catalog.pg_proc p
      JOIN pg_catalog.pg_roles r ON pg_catalog.has_function_privilege(r.oid, p.oid, 'EXECUTE')
     WHERE p.pronamespace = v_base_oid
       AND p.proname = 'custody_transition'
       AND r.oid <> v_owner_oid
       AND NOT r.rolsuper;

    IF v_runtime = v_operator OR v_runtime = CURRENT_USER OR v_operator = CURRENT_USER THEN
        RAISE EXCEPTION 'distinct owner, runtime and operator roles required' USING ERRCODE = '55000';
    END IF;

    EXECUTE format('SELECT installation FROM %I.authority WHERE singleton AND protocol = 1', v_base)
       INTO STRICT v_installation;

    SELECT oid INTO v_ext_oid FROM pg_catalog.pg_namespace WHERE nspname = v_ext;
    IF v_ext_oid IS NOT NULL THEN
        -- Idempotent retry: verify.sql enforces exact definitions, constraints, triggers and grants.
        RETURN;
    END IF;

    EXECUTE format('CREATE SCHEMA %I', v_ext);
    EXECUTE format('REVOKE ALL ON SCHEMA %I FROM PUBLIC', v_ext);

    EXECUTE format($sql$
        CREATE TABLE %1$I.extension_meta (
            singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
            version INTEGER NOT NULL CHECK (version = 1),
            base_schema TEXT NOT NULL,
            runtime_role TEXT NOT NULL,
            operator_role TEXT NOT NULL,
            routine_digests JSONB NOT NULL
        );

        CREATE TABLE %1$I.cutover (
            singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
            installation UUID NOT NULL REFERENCES %2$I.authority(installation),
            cutover_sequence BIGINT NOT NULL CHECK (cutover_sequence >= -1),
            cutover_digest BYTEA CHECK (
                (cutover_sequence = -1 AND cutover_digest IS NULL)
                OR (cutover_sequence >= 0 AND cutover_digest IS NOT NULL AND octet_length(cutover_digest) = 32)
            )
        );

        CREATE TABLE %1$I.recovery_reports (
            installation UUID NOT NULL REFERENCES %2$I.authority(installation),
            evidence_id UUID NOT NULL,
            workspace_id UUID NOT NULL,
            hold_generation UUID NOT NULL,
            hold_position UUID NOT NULL,
            markers_json JSONB NOT NULL,
            canonical_release_payload BYTEA NOT NULL,
            participants_json JSONB NOT NULL,
            manifest_digest TEXT NOT NULL CHECK (manifest_digest ~ '^[0-9a-f]{64}$'),
            recorded_sequence BIGINT NOT NULL CHECK (recorded_sequence >= 0),
            report_order BIGINT NOT NULL CHECK (report_order > 0),
            inputs_digest TEXT NOT NULL CHECK (inputs_digest ~ '^[0-9a-f]{64}$'),
            PRIMARY KEY (installation, evidence_id),
            UNIQUE (installation, workspace_id, hold_generation, report_order)
        );

        CREATE TABLE %1$I.reconciliation_pending (
            installation UUID NOT NULL,
            evidence_id UUID NOT NULL,
            operation_id UUID NOT NULL,
            site_id UUID NOT NULL,
            expected_revision BIGINT NOT NULL CHECK (expected_revision > 0),
            PRIMARY KEY (installation, evidence_id),
            CONSTRAINT uq_reconciliation_pending_operation UNIQUE (installation, operation_id),
            CONSTRAINT fk_reconciliation_pending_report
                FOREIGN KEY (installation, evidence_id)
                REFERENCES %1$I.recovery_reports(installation, evidence_id)
        );

        CREATE TABLE %1$I.reconciliation_steps (
            installation UUID NOT NULL,
            operation_id UUID NOT NULL,
            step_key TEXT NOT NULL CHECK (octet_length(step_key) BETWEEN 1 AND 128 AND step_key ~ '^[a-z0-9._:-]+$'),
            step_value BYTEA NOT NULL CHECK (octet_length(step_value) <= 512),
            PRIMARY KEY (installation, operation_id, step_key),
            CONSTRAINT fk_reconciliation_steps_pending
                FOREIGN KEY (installation, operation_id)
                REFERENCES %1$I.reconciliation_pending(installation, operation_id)
        );

        CREATE TABLE %1$I.reconciliation_consumed (
            installation UUID NOT NULL,
            evidence_id UUID NOT NULL,
            operation_id UUID NOT NULL,
            PRIMARY KEY (installation, evidence_id),
            CONSTRAINT fk_reconciliation_consumed_pending
                FOREIGN KEY (installation, evidence_id)
                REFERENCES %1$I.reconciliation_pending(installation, evidence_id),
            CONSTRAINT fk_reconciliation_consumed_operation
                FOREIGN KEY (installation, operation_id)
                REFERENCES %1$I.reconciliation_pending(installation, operation_id)
        );
    $sql$, v_ext, v_base);

    -- Record immutable cutover: (-1, NULL) pre-ENROLL or (head.sequence, head.digest) if already enrolled.
    EXECUTE format(
        'SELECT j.sequence, j.digest FROM %1$I.head h JOIN %1$I.journal j USING (installation, digest) WHERE h.installation = $1',
        v_base
    ) INTO v_cutover_seq, v_cutover_dig USING v_installation;

    IF v_cutover_seq IS NULL THEN
        v_cutover_seq := -1;
        v_cutover_dig := NULL;
    END IF;

    EXECUTE format(
        'INSERT INTO %1$I.cutover(singleton, installation, cutover_sequence, cutover_digest) VALUES (TRUE, $1, $2, $3)',
        v_ext
    ) USING v_installation, v_cutover_seq, v_cutover_dig;

    -- Helper 1: prevent post-cutover direct custody RELEASE (PG 16 SESSION_USER <> witnessRuntime).
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.guard_post_cutover_release() RETURNS trigger
        LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, %1$I, %2$I, pg_temp AS $body$
        DECLARE
            v_rt text;
        BEGIN
            IF NEW.kind = 7 THEN
                SELECT runtime_role INTO STRICT v_rt FROM %1$I.extension_meta WHERE singleton;
                IF SESSION_USER <> v_rt THEN
                    RAISE EXCEPTION 'post-cutover direct custody release refused' USING ERRCODE = '42501';
                END IF;
            END IF;
            RETURN NEW;
        END
        $body$;
    $fn$, v_ext, v_base);

    EXECUTE format(
        'CREATE TRIGGER trg_custody_v1_post_cutover_release BEFORE INSERT ON %2$I.journal ' ||
        'FOR EACH ROW EXECUTE FUNCTION %1$I.guard_post_cutover_release()',
        v_ext, v_base
    );

    -- Helper 2: immutable cutover table protection.
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.guard_immutable_cutover() RETURNS trigger
        LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, %1$I, pg_temp AS $body$
        BEGIN
            RAISE EXCEPTION 'cutover record is immutable' USING ERRCODE = '42501';
        END
        $body$;
    $fn$, v_ext);

    EXECUTE format(
        'CREATE TRIGGER trg_custody_v1_immutable_cutover BEFORE UPDATE OR DELETE ON %1$I.cutover ' ||
        'FOR EACH ROW EXECUTE FUNCTION %1$I.guard_immutable_cutover()',
        v_ext
    );

    -- Helper 3: check adjacent-barrier reconstructions_complete + settled-held workspace fold at current committed_prefix.
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.evaluate_workspace_hold(
            p_installation uuid,
            p_workspace_id uuid,
            p_hold_generation uuid,
            p_hold_position uuid
        ) RETURNS boolean
        LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, %1$I, %2$I, pg_temp AS $body$
        DECLARE
            r record;
            v_payload jsonb;
            v_retired boolean := false;
            v_waiting_seq bigint := NULL;
            v_waiting_payload jsonb := NULL;
            v_phase text := 'UNUSED';
            v_joined boolean := false;
            v_pos uuid := NULL;
            v_hold_gen uuid := NULL;
            v_pending uuid := NULL;
            v_has_rows boolean := false;
        BEGIN
            FOR r IN
                SELECT sequence, kind, frame
                  FROM %2$I.committed_prefix
                 WHERE installation = p_installation
                 ORDER BY sequence ASC
            LOOP
                v_has_rows := true;
                IF r.kind = 6 THEN
                    v_retired := true;
                END IF;
                IF r.kind = 1 OR r.kind = 6 THEN
                    IF v_waiting_seq IS NOT NULL THEN
                        RETURN false;
                    END IF;
                    CONTINUE;
                END IF;
                v_payload := convert_from(substring(r.frame FROM 87), 'UTF8')::jsonb;
                IF v_waiting_seq IS NOT NULL THEN
                    IF r.sequence <> v_waiting_seq + 1
                       OR r.kind <> 5
                       OR NOT (v_payload ? 'rebuild')
                       OR (v_payload->>'complete')::boolean IS DISTINCT FROM true
                       OR (v_payload - 'complete') IS DISTINCT FROM (v_waiting_payload - 'complete') THEN
                        RETURN false;
                    END IF;
                    v_waiting_seq := NULL;
                    v_waiting_payload := NULL;
                    v_hold_gen := (v_payload->>'rebuild')::uuid;
                    v_pos := v_hold_gen;
                    v_phase := 'HELD';
                    CONTINUE;
                END IF;
                IF r.kind = 5 AND (v_payload ? 'rebuild') THEN
                    IF (v_payload->>'complete')::boolean = false THEN
                        v_waiting_seq := r.sequence;
                        v_waiting_payload := v_payload;
                        CONTINUE;
                    ELSE
                        RETURN false;
                    END IF;
                END IF;
                IF r.kind = 2 AND get_byte(r.frame, 0) = 2 AND v_payload->>'kind' = 'registered-migration-pin' THEN
                    CONTINUE;
                END IF;
                IF (v_payload->>'workspace_id')::uuid = p_workspace_id THEN
                    IF r.kind = 2 THEN
                        v_joined := true;
                        v_phase := 'READY';
                        v_pos := (v_payload->>'position')::uuid;
                    ELSIF r.kind = 3 THEN
                        v_phase := 'PENDING';
                        v_pending := (v_payload->>'operation_id')::uuid;
                        v_pos := (v_payload->>'position')::uuid;
                    ELSIF r.kind = 4 THEN
                        v_pending := NULL;
                        IF v_phase <> 'HELD' THEN
                            v_phase := 'READY';
                        END IF;
                        v_pos := (v_payload->>'position')::uuid;
                    ELSIF r.kind = 5 THEN
                        v_phase := 'HELD';
                        v_hold_gen := (v_payload->>'position')::uuid;
                        v_pos := v_hold_gen;
                    ELSIF r.kind = 7 THEN
                        v_hold_gen := NULL;
                        v_phase := CASE WHEN v_joined THEN 'READY' ELSE 'UNUSED' END;
                        v_pos := (v_payload->>'position')::uuid;
                    END IF;
                END IF;
            END LOOP;
            IF NOT v_has_rows OR v_retired OR v_waiting_seq IS NOT NULL THEN
                RETURN false;
            END IF;
            RETURN v_phase = 'HELD'
               AND v_pending IS NULL
               AND v_hold_gen = p_hold_generation
               AND v_pos = p_hold_position;
        END
        $body$;
    $fn$, v_ext, v_base);

    -- Helper 4: Current(E) predicate evaluated atomically on committed_prefix + R1.
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.is_current_report(
            p_installation uuid,
            p_evidence_id uuid
        ) RETURNS boolean
        LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, %1$I, %2$I, pg_temp AS $body$
        DECLARE
            v_rep record;
            v_cut record;
            v_head_seq bigint;
            v_max_order bigint;
        BEGIN
            SELECT * INTO v_rep
              FROM %1$I.recovery_reports
             WHERE installation = p_installation AND evidence_id = p_evidence_id;
            IF NOT FOUND THEN
                RETURN false;
            END IF;
            SELECT sequence INTO v_head_seq
              FROM %2$I.committed
             WHERE installation = p_installation;
            IF NOT FOUND THEN
                RETURN false;
            END IF;
            SELECT cutover_sequence, cutover_digest INTO STRICT v_cut
              FROM %1$I.cutover
             WHERE singleton AND installation = p_installation;
            IF v_rep.recorded_sequence < GREATEST(0::bigint, v_cut.cutover_sequence)
               OR v_rep.recorded_sequence > v_head_seq THEN
                RETURN false;
            END IF;
            IF NOT %1$I.evaluate_workspace_hold(
                p_installation, v_rep.workspace_id, v_rep.hold_generation, v_rep.hold_position
            ) THEN
                RETURN false;
            END IF;
            SELECT max(report_order) INTO v_max_order
              FROM %1$I.recovery_reports
             WHERE installation = p_installation
               AND workspace_id = v_rep.workspace_id
               AND hold_generation = v_rep.hold_generation;
            RETURN v_rep.report_order = v_max_order;
        END
        $body$;
    $fn$, v_ext, v_base);

    -- Helper 5: shared E-12(ii) relational consistency verifier.
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.verify_extension_consistency(
            p_installation uuid,
            p_witness uuid
        ) RETURNS boolean
        LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, %1$I, %2$I, pg_temp AS $body$
        DECLARE
            v_cut record;
            v_head_seq bigint;
            v_cut_entry_digest bytea;
            v_rel record;
            v_rel_pos uuid;
            v_rel_payload bytea;
            v_rep record;
            v_pend record;
            v_cons record;
        BEGIN
            IF NOT %2$I.pinned_primary()
               OR NOT EXISTS (
                   SELECT 1 FROM %2$I.authority
                    WHERE installation = p_installation AND witness = p_witness AND protocol = 1
               ) THEN
                RETURN false;
            END IF;

            SELECT cutover_sequence, cutover_digest INTO v_cut
              FROM %1$I.cutover
             WHERE singleton AND installation = p_installation;
            IF NOT FOUND THEN
                RETURN false;
            END IF;

            SELECT sequence INTO v_head_seq
              FROM %2$I.committed
             WHERE installation = p_installation AND witness = p_witness;

            -- (a) cutover validity
            IF v_head_seq IS NULL THEN
                IF v_cut.cutover_sequence <> -1 OR v_cut.cutover_digest IS NOT NULL THEN
                    RETURN false;
                END IF;
                IF EXISTS (SELECT 1 FROM %1$I.recovery_reports WHERE installation = p_installation)
                   OR EXISTS (SELECT 1 FROM %1$I.reconciliation_pending WHERE installation = p_installation) THEN
                    RETURN false;
                END IF;
                RETURN true;
            END IF;

            IF v_cut.cutover_sequence >= 0 THEN
                IF v_cut.cutover_sequence > v_head_seq THEN
                    RETURN false;
                END IF;
                SELECT digest INTO v_cut_entry_digest
                  FROM %2$I.committed_prefix
                 WHERE installation = p_installation AND sequence = v_cut.cutover_sequence;
                IF NOT FOUND OR v_cut_entry_digest IS DISTINCT FROM v_cut.cutover_digest THEN
                    RETURN false;
                END IF;
            END IF;

            -- (b) every R1 satisfies max(0, cutover_sequence) <= recorded_sequence <= head.sequence
            IF EXISTS (
                SELECT 1 FROM %1$I.recovery_reports
                 WHERE installation = p_installation
                   AND (recorded_sequence < GREATEST(0::bigint, v_cut.cutover_sequence)
                        OR recorded_sequence > v_head_seq)
            ) THEN
                RETURN false;
            END IF;

            -- (c) every R2 has same-installation R1, unique O, and every R4/R3 has matching R2
            IF EXISTS (
                SELECT 1 FROM %1$I.reconciliation_pending r2
                 WHERE r2.installation = p_installation
                   AND NOT EXISTS (
                       SELECT 1 FROM %1$I.recovery_reports r1
                        WHERE r1.installation = r2.installation AND r1.evidence_id = r2.evidence_id
                   )
            ) THEN
                RETURN false;
            END IF;

            IF EXISTS (
                SELECT 1 FROM %1$I.reconciliation_pending
                 WHERE installation = p_installation
                 GROUP BY operation_id
                HAVING count(*) > 1
            ) THEN
                RETURN false;
            END IF;

            IF EXISTS (
                SELECT 1 FROM %1$I.reconciliation_consumed r4
                 WHERE r4.installation = p_installation
                   AND NOT EXISTS (
                       SELECT 1 FROM %1$I.reconciliation_pending r2
                        WHERE r2.installation = r4.installation
                          AND r2.evidence_id = r4.evidence_id
                          AND r2.operation_id = r4.operation_id
                   )
            ) THEN
                RETURN false;
            END IF;

            IF EXISTS (
                SELECT 1 FROM %1$I.reconciliation_steps r3
                 WHERE r3.installation = p_installation
                   AND NOT EXISTS (
                       SELECT 1 FROM %1$I.reconciliation_pending r2
                        WHERE r2.installation = r3.installation AND r2.operation_id = r3.operation_id
                   )
            ) THEN
                RETURN false;
            END IF;

            -- (d) RELEASE attribution across cutover
            FOR v_rel IN
                SELECT sequence, frame
                  FROM %2$I.committed_prefix
                 WHERE installation = p_installation AND kind = 7
                 ORDER BY sequence ASC
            LOOP
                v_rel_payload := substring(v_rel.frame FROM 87);
                v_rel_pos := (convert_from(v_rel_payload, 'UTF8')::jsonb->>'position')::uuid;
                SELECT * INTO v_rep
                  FROM %1$I.recovery_reports
                 WHERE installation = p_installation AND evidence_id = v_rel_pos;
                IF v_rel.sequence <= v_cut.cutover_sequence THEN
                    IF FOUND THEN
                        RETURN false;
                    END IF;
                ELSE
                    IF NOT FOUND THEN
                        RETURN false;
                    END IF;
                    IF NOT (v_rep.recorded_sequence < v_rel.sequence AND v_rel.sequence <= v_head_seq) THEN
                        RETURN false;
                    END IF;
                    IF v_rep.canonical_release_payload IS DISTINCT FROM v_rel_payload THEN
                        RETURN false;
                    END IF;
                    SELECT * INTO v_pend
                      FROM %1$I.reconciliation_pending
                     WHERE installation = p_installation AND evidence_id = v_rel_pos;
                    IF NOT FOUND THEN
                        RETURN false;
                    END IF;
                    SELECT * INTO v_cons
                      FROM %1$I.reconciliation_consumed
                     WHERE installation = p_installation AND evidence_id = v_rel_pos AND operation_id = v_pend.operation_id;
                    IF NOT FOUND THEN
                        RETURN false;
                    END IF;
                END IF;
            END LOOP;

            RETURN true;
        END
        $body$;
    $fn$, v_ext, v_base);

    -- Custody routine 1: record_report (R1)
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.record_report(
            p_installation uuid,
            p_witness uuid,
            p_expected_head bytea,
            p_evidence_id uuid,
            p_workspace_id uuid,
            p_hold_generation uuid,
            p_hold_position uuid,
            p_markers jsonb,
            p_canonical_release_payload bytea,
            p_participants jsonb,
            p_manifest_digest text,
            p_inputs_digest text
        ) RETURNS uuid
        LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, %1$I, %2$I, pg_temp AS $body$
        DECLARE
            v_head record;
            v_live record;
            v_cut record;
        BEGIN
            IF pg_catalog.pg_is_in_recovery()
               OR pg_catalog.current_setting('synchronous_commit') <> 'on'
               OR pg_catalog.current_setting('fsync') <> 'on'
               OR pg_catalog.current_setting('full_page_writes') <> 'on'
               OR NOT %2$I.pinned_primary()
               OR NOT EXISTS (
                   SELECT 1 FROM %2$I.authority
                    WHERE installation = p_installation AND witness = p_witness AND protocol = 1
               ) THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            PERFORM FROM %2$I.head WHERE installation = p_installation FOR UPDATE;
            IF NOT FOUND THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            IF NOT %1$I.verify_extension_consistency(p_installation, p_witness) THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            SELECT j.sequence, j.digest INTO STRICT v_head
              FROM %2$I.head h JOIN %2$I.journal j USING (installation, digest)
             WHERE h.installation = p_installation;

            IF v_head.digest IS DISTINCT FROM p_expected_head THEN
                RAISE EXCEPTION 'stale_head' USING ERRCODE = 'P0003';
            END IF;

            SELECT cutover_sequence INTO STRICT v_cut
              FROM %1$I.cutover WHERE singleton AND installation = p_installation;
            IF v_head.sequence < GREATEST(0::bigint, v_cut.cutover_sequence) THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            IF NOT %1$I.evaluate_workspace_hold(
                p_installation, p_workspace_id, p_hold_generation, p_hold_position
            ) THEN
                RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001';
            END IF;

            SELECT * INTO v_live
              FROM %1$I.recovery_reports
             WHERE installation = p_installation
               AND workspace_id = p_workspace_id
               AND hold_generation = p_hold_generation
             ORDER BY report_order DESC
             LIMIT 1;

            IF FOUND THEN
                IF v_live.inputs_digest = p_inputs_digest THEN
                    RETURN v_live.evidence_id;
                END IF;
                IF EXISTS (
                    SELECT 1 FROM %1$I.reconciliation_consumed
                     WHERE installation = p_installation AND evidence_id = v_live.evidence_id
                ) THEN
                    RAISE EXCEPTION 'report_consumed' USING ERRCODE = 'P0001';
                END IF;
                INSERT INTO %1$I.recovery_reports (
                    installation, evidence_id, workspace_id, hold_generation, hold_position,
                    markers_json, canonical_release_payload, participants_json, manifest_digest,
                    recorded_sequence, report_order, inputs_digest
                ) VALUES (
                    p_installation, p_evidence_id, p_workspace_id, p_hold_generation, p_hold_position,
                    p_markers, p_canonical_release_payload, p_participants, p_manifest_digest,
                    v_head.sequence, v_live.report_order + 1, p_inputs_digest
                );
            ELSE
                INSERT INTO %1$I.recovery_reports (
                    installation, evidence_id, workspace_id, hold_generation, hold_position,
                    markers_json, canonical_release_payload, participants_json, manifest_digest,
                    recorded_sequence, report_order, inputs_digest
                ) VALUES (
                    p_installation, p_evidence_id, p_workspace_id, p_hold_generation, p_hold_position,
                    p_markers, p_canonical_release_payload, p_participants, p_manifest_digest,
                    v_head.sequence, 1, p_inputs_digest
                );
            END IF;

            RETURN p_evidence_id;
        END
        $body$;
    $fn$, v_ext, v_base);

    -- Custody routine 2: append_registered_migration_pin (level-2 journal frame)
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.append_registered_migration_pin(
            p_installation uuid,
            p_witness uuid,
            p_expected_head bytea,
            p_prior_fence bigint,
            p_workspace_id uuid,
            p_binding_id uuid,
            p_binding_generation bigint,
            p_operation_id uuid,
            p_payload bytea
        ) RETURNS bytea
        LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, %1$I, %2$I, pg_temp AS $body$
        DECLARE
            v_prior record;
            v_existing record;
            v_payload_json jsonb;
            v_next_seq bigint;
            v_encoded bytea;
            v_next_digest bytea;
        BEGIN
            IF pg_catalog.pg_is_in_recovery()
               OR pg_catalog.current_setting('synchronous_commit') <> 'on'
               OR pg_catalog.current_setting('fsync') <> 'on'
               OR pg_catalog.current_setting('full_page_writes') <> 'on'
               OR NOT %2$I.pinned_primary()
               OR NOT EXISTS (
                   SELECT 1 FROM %2$I.authority
                    WHERE installation = p_installation AND witness = p_witness AND protocol = 1
               )
               OR p_payload IS NULL OR octet_length(p_payload) NOT BETWEEN 1 AND 1048490 THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            PERFORM FROM %2$I.head WHERE installation = p_installation FOR UPDATE;
            IF NOT FOUND THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            v_payload_json := convert_from(p_payload, 'UTF8')::jsonb;
            IF (v_payload_json->>'format')::integer IS DISTINCT FROM 2
               OR v_payload_json->>'kind' IS DISTINCT FROM 'registered-migration-pin'
               OR (v_payload_json->>'installation_id')::uuid IS DISTINCT FROM p_installation
               OR (v_payload_json->>'workspace_id')::uuid IS DISTINCT FROM p_workspace_id
               OR (v_payload_json->>'binding_id')::uuid IS DISTINCT FROM p_binding_id
               OR (v_payload_json->>'binding_generation')::bigint IS DISTINCT FROM p_binding_generation
               OR (v_payload_json->>'operation_id')::uuid IS DISTINCT FROM p_operation_id THEN
                RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001';
            END IF;

            -- Check existing pin for (installation, workspace, binding, generation) in committed_prefix
            SELECT digest, substring(frame FROM 87) AS payload INTO v_existing
              FROM %2$I.committed_prefix
             WHERE installation = p_installation
               AND kind = 2
               AND get_byte(frame, 0) = 2
               AND (convert_from(substring(frame FROM 87), 'UTF8')::jsonb->>'kind') = 'registered-migration-pin'
               AND (convert_from(substring(frame FROM 87), 'UTF8')::jsonb->>'workspace_id')::uuid = p_workspace_id
               AND (convert_from(substring(frame FROM 87), 'UTF8')::jsonb->>'binding_id')::uuid = p_binding_id
               AND (convert_from(substring(frame FROM 87), 'UTF8')::jsonb->>'binding_generation')::bigint = p_binding_generation
             LIMIT 1;
            IF FOUND THEN
                IF v_existing.payload = p_payload THEN
                    RETURN v_existing.digest;
                END IF;
                RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001';
            END IF;

            SELECT j.sequence, j.fence, j.digest, j.kind INTO STRICT v_prior
              FROM %2$I.head h JOIN %2$I.journal j USING (installation, digest)
             WHERE h.installation = p_installation;

            IF v_prior.digest IS DISTINCT FROM p_expected_head
               OR v_prior.fence IS DISTINCT FROM p_prior_fence
               OR v_prior.kind = 6 THEN
                RAISE EXCEPTION 'stale_head' USING ERRCODE = 'P0003';
            END IF;

            v_next_seq := v_prior.sequence + 1;
            v_encoded := decode('02', 'hex')
                || uuid_send(p_installation)
                || uuid_send(p_witness)
                || int8send(v_next_seq)
                || int8send(v_prior.fence)
                || p_expected_head
                || set_byte(decode('00', 'hex'), 0, 2)
                || int4send(octet_length(p_payload))
                || p_payload;

            INSERT INTO %2$I.journal(installation, sequence, fence, predecessor, kind, frame)
            VALUES (p_installation, v_next_seq, v_prior.fence, p_expected_head, 2, v_encoded)
            RETURNING digest INTO v_next_digest;

            UPDATE %2$I.head SET digest = v_next_digest
             WHERE installation = p_installation AND digest = p_expected_head;
            IF NOT FOUND THEN
                RAISE EXCEPTION 'stale_head' USING ERRCODE = 'P0003';
            END IF;

            RETURN v_next_digest;
        END
        $body$;
    $fn$, v_ext, v_base);

    -- Runtime routine 1: begin_reconciliation (R2)
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.begin_reconciliation(
            p_installation uuid,
            p_witness uuid,
            p_evidence_id uuid,
            p_workspace_id uuid,
            p_hold_generation uuid,
            p_manifest_digest text,
            p_site_id uuid,
            p_expected_revision bigint,
            p_operation_id uuid
        ) RETURNS uuid
        LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, %1$I, %2$I, pg_temp AS $body$
        DECLARE
            v_rep record;
            v_existing record;
        BEGIN
            IF pg_catalog.pg_is_in_recovery()
               OR pg_catalog.current_setting('synchronous_commit') <> 'on'
               OR pg_catalog.current_setting('fsync') <> 'on'
               OR pg_catalog.current_setting('full_page_writes') <> 'on'
               OR NOT %2$I.pinned_primary()
               OR NOT EXISTS (
                   SELECT 1 FROM %2$I.authority
                    WHERE installation = p_installation AND witness = p_witness AND protocol = 1
               ) THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            PERFORM FROM %2$I.head WHERE installation = p_installation FOR UPDATE;
            IF NOT FOUND THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            SELECT * INTO v_rep
              FROM %1$I.recovery_reports
             WHERE installation = p_installation AND evidence_id = p_evidence_id;
            IF NOT FOUND
               OR v_rep.workspace_id IS DISTINCT FROM p_workspace_id
               OR v_rep.hold_generation IS DISTINCT FROM p_hold_generation
               OR v_rep.manifest_digest IS DISTINCT FROM p_manifest_digest
               OR NOT %1$I.is_current_report(p_installation, p_evidence_id) THEN
                RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001';
            END IF;

            IF EXISTS (
                SELECT 1 FROM %1$I.reconciliation_pending
                 WHERE installation = p_installation
                   AND operation_id = p_operation_id
                   AND evidence_id <> p_evidence_id
            ) THEN
                RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001';
            END IF;

            SELECT * INTO v_existing
              FROM %1$I.reconciliation_pending
             WHERE installation = p_installation AND evidence_id = p_evidence_id;
            IF FOUND THEN
                IF v_existing.site_id = p_site_id AND v_existing.expected_revision = p_expected_revision THEN
                    RETURN v_existing.operation_id;
                END IF;
                RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001';
            END IF;

            INSERT INTO %1$I.reconciliation_pending (
                installation, evidence_id, operation_id, site_id, expected_revision
            ) VALUES (
                p_installation, p_evidence_id, p_operation_id, p_site_id, p_expected_revision
            );
            RETURN p_operation_id;
        END
        $body$;
    $fn$, v_ext, v_base);

    -- Runtime routine 2: record_step (R3)
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.record_step(
            p_installation uuid,
            p_witness uuid,
            p_operation_id uuid,
            p_step_key text,
            p_step_value bytea
        ) RETURNS void
        LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, %1$I, %2$I, pg_temp AS $body$
        DECLARE
            v_pend record;
            v_existing bytea;
            v_count integer;
        BEGIN
            IF pg_catalog.pg_is_in_recovery()
               OR pg_catalog.current_setting('synchronous_commit') <> 'on'
               OR pg_catalog.current_setting('fsync') <> 'on'
               OR pg_catalog.current_setting('full_page_writes') <> 'on'
               OR NOT %2$I.pinned_primary()
               OR NOT EXISTS (
                   SELECT 1 FROM %2$I.authority
                    WHERE installation = p_installation AND witness = p_witness AND protocol = 1
               ) THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            IF p_step_key IS NULL OR octet_length(p_step_key) NOT BETWEEN 1 AND 128
               OR p_step_key !~ '^[a-z0-9._:-]+$'
               OR p_step_value IS NULL OR octet_length(p_step_value) > 512 THEN
                RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001';
            END IF;

            PERFORM FROM %2$I.head WHERE installation = p_installation FOR UPDATE;
            IF NOT FOUND THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            SELECT * INTO v_pend
              FROM %1$I.reconciliation_pending
             WHERE installation = p_installation AND operation_id = p_operation_id;
            IF NOT FOUND
               OR NOT %1$I.is_current_report(p_installation, v_pend.evidence_id)
               OR EXISTS (
                   SELECT 1 FROM %1$I.reconciliation_consumed
                    WHERE installation = p_installation AND evidence_id = v_pend.evidence_id
               ) THEN
                RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001';
            END IF;

            SELECT step_value INTO v_existing
              FROM %1$I.reconciliation_steps
             WHERE installation = p_installation AND operation_id = p_operation_id AND step_key = p_step_key;
            IF FOUND THEN
                IF v_existing = p_step_value THEN
                    RETURN;
                END IF;
                RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001';
            END IF;

            SELECT count(*) INTO v_count
              FROM %1$I.reconciliation_steps
             WHERE installation = p_installation AND operation_id = p_operation_id;
            IF v_count >= 64 THEN
                RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001';
            END IF;

            INSERT INTO %1$I.reconciliation_steps(installation, operation_id, step_key, step_value)
            VALUES (p_installation, p_operation_id, p_step_key, p_step_value);
        END
        $body$;
    $fn$, v_ext, v_base);

    -- Runtime routine 3: consume_report (R4)
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.consume_report(
            p_installation uuid,
            p_witness uuid,
            p_evidence_id uuid,
            p_operation_id uuid
        ) RETURNS void
        LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, %1$I, %2$I, pg_temp AS $body$
        DECLARE
            v_pend record;
            v_cons record;
        BEGIN
            IF pg_catalog.pg_is_in_recovery()
               OR pg_catalog.current_setting('synchronous_commit') <> 'on'
               OR pg_catalog.current_setting('fsync') <> 'on'
               OR pg_catalog.current_setting('full_page_writes') <> 'on'
               OR NOT %2$I.pinned_primary()
               OR NOT EXISTS (
                   SELECT 1 FROM %2$I.authority
                    WHERE installation = p_installation AND witness = p_witness AND protocol = 1
               ) THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            PERFORM FROM %2$I.head WHERE installation = p_installation FOR UPDATE;
            IF NOT FOUND THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            IF NOT %1$I.is_current_report(p_installation, p_evidence_id) THEN
                RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001';
            END IF;

            SELECT * INTO v_pend
              FROM %1$I.reconciliation_pending
             WHERE installation = p_installation AND evidence_id = p_evidence_id AND operation_id = p_operation_id;
            IF NOT FOUND THEN
                RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001';
            END IF;

            SELECT * INTO v_cons
              FROM %1$I.reconciliation_consumed
             WHERE installation = p_installation AND evidence_id = p_evidence_id;
            IF FOUND THEN
                IF v_cons.operation_id = p_operation_id THEN
                    RETURN;
                END IF;
                RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001';
            END IF;

            INSERT INTO %1$I.reconciliation_consumed(installation, evidence_id, operation_id)
            VALUES (p_installation, p_evidence_id, p_operation_id);
        END
        $body$;
    $fn$, v_ext, v_base);

    -- Runtime routine 4: reconciled_release (J, E-7)
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.reconciled_release(
            p_installation uuid,
            p_witness uuid,
            p_evidence_id uuid,
            p_operation_id uuid,
            p_proposed_payload bytea
        ) RETURNS bytea
        LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, %1$I, %2$I, pg_temp AS $body$
        DECLARE
            v_rep record;
            v_head record;
        BEGIN
            IF pg_catalog.pg_is_in_recovery()
               OR pg_catalog.current_setting('synchronous_commit') <> 'on'
               OR pg_catalog.current_setting('fsync') <> 'on'
               OR pg_catalog.current_setting('full_page_writes') <> 'on'
               OR NOT %2$I.pinned_primary()
               OR NOT EXISTS (
                   SELECT 1 FROM %2$I.authority
                    WHERE installation = p_installation AND witness = p_witness AND protocol = 1
               ) THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            PERFORM FROM %2$I.head WHERE installation = p_installation FOR UPDATE;
            IF NOT FOUND THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            IF NOT %1$I.is_current_report(p_installation, p_evidence_id) THEN
                RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001';
            END IF;

            SELECT * INTO STRICT v_rep
              FROM %1$I.recovery_reports
             WHERE installation = p_installation AND evidence_id = p_evidence_id;

            IF NOT EXISTS (
                SELECT 1 FROM %1$I.reconciliation_consumed
                 WHERE installation = p_installation AND evidence_id = p_evidence_id AND operation_id = p_operation_id
            ) THEN
                RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001';
            END IF;

            IF v_rep.canonical_release_payload IS DISTINCT FROM p_proposed_payload THEN
                RAISE EXCEPTION 'refused' USING ERRCODE = 'P0001';
            END IF;

            SELECT j.digest, j.fence INTO STRICT v_head
              FROM %2$I.head h JOIN %2$I.journal j USING (installation, digest)
             WHERE h.installation = p_installation;

            RETURN %2$I.append_checked(
                p_installation, p_witness, v_head.digest, v_head.fence, v_head.fence, 7, p_proposed_payload
            );
        END
        $body$;
    $fn$, v_ext, v_base);

    -- Shared read routine 1: find_report
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.find_report(
            p_installation uuid,
            p_witness uuid,
            p_evidence_id uuid
        ) RETURNS TABLE (
            evidence_id uuid,
            installation uuid,
            workspace_id uuid,
            hold_generation uuid,
            hold_position uuid,
            markers_json jsonb,
            participants_json jsonb,
            manifest_digest text,
            consumed_by uuid
        )
        LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, %1$I, %2$I, pg_temp AS $body$
        BEGIN
            IF NOT %2$I.pinned_primary()
               OR NOT EXISTS (
                   SELECT 1 FROM %2$I.authority
                    WHERE authority.installation = p_installation AND authority.witness = p_witness AND protocol = 1
               ) THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            IF NOT %1$I.is_current_report(p_installation, p_evidence_id) THEN
                RETURN;
            END IF;

            RETURN QUERY
            SELECT r.evidence_id, r.installation, r.workspace_id, r.hold_generation, r.hold_position,
                   r.markers_json, r.participants_json, r.manifest_digest, c.operation_id
              FROM %1$I.recovery_reports r
              LEFT JOIN %1$I.reconciliation_consumed c
                ON c.installation = r.installation AND c.evidence_id = r.evidence_id
             WHERE r.installation = p_installation AND r.evidence_id = p_evidence_id;
        END
        $body$;
    $fn$, v_ext, v_base);

    -- Shared read routine 2: pending_reconciliation
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.pending_reconciliation(
            p_installation uuid,
            p_witness uuid,
            p_evidence_id uuid
        ) RETURNS uuid
        LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, %1$I, %2$I, pg_temp AS $body$
        DECLARE
            v_op uuid;
        BEGIN
            IF NOT %2$I.pinned_primary()
               OR NOT EXISTS (
                   SELECT 1 FROM %2$I.authority
                    WHERE installation = p_installation AND witness = p_witness AND protocol = 1
               ) THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            SELECT operation_id INTO v_op
              FROM %1$I.reconciliation_pending
             WHERE installation = p_installation AND evidence_id = p_evidence_id;
            RETURN v_op;
        END
        $body$;
    $fn$, v_ext, v_base);

    -- Shared read routine 3: lookup_registered_migration_pin
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.lookup_registered_migration_pin(
            p_installation uuid,
            p_witness uuid,
            p_workspace_id uuid,
            p_binding_id uuid,
            p_binding_generation bigint
        ) RETURNS bytea
        LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, %1$I, %2$I, pg_temp AS $body$
        DECLARE
            v_payload bytea;
        BEGIN
            IF NOT %2$I.pinned_primary()
               OR NOT EXISTS (
                   SELECT 1 FROM %2$I.authority
                    WHERE installation = p_installation AND witness = p_witness AND protocol = 1
               ) THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            SELECT substring(frame FROM 87) INTO v_payload
              FROM %2$I.committed_prefix
             WHERE installation = p_installation
               AND kind = 2
               AND get_byte(frame, 0) = 2
               AND (convert_from(substring(frame FROM 87), 'UTF8')::jsonb->>'kind') = 'registered-migration-pin'
               AND (convert_from(substring(frame FROM 87), 'UTF8')::jsonb->>'workspace_id')::uuid = p_workspace_id
               AND (convert_from(substring(frame FROM 87), 'UTF8')::jsonb->>'binding_id')::uuid = p_binding_id
               AND (convert_from(substring(frame FROM 87), 'UTF8')::jsonb->>'binding_generation')::bigint = p_binding_generation
             ORDER BY sequence DESC
             LIMIT 1;
            RETURN v_payload;
        END
        $body$;
    $fn$, v_ext, v_base);

    -- Shared read routine 4: operation_view (E-9(a))
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.operation_view(
            p_installation uuid,
            p_witness uuid,
            p_evidence_id uuid,
            p_operation_id uuid
        ) RETURNS jsonb
        LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, %1$I, %2$I, pg_temp AS $body$
        DECLARE
            v_rep record;
            v_pend record;
            v_cons boolean;
            v_cur boolean;
            v_rel_seq bigint;
            v_steps jsonb;
            v_target_eid uuid;
        BEGIN
            IF NOT %1$I.verify_extension_consistency(p_installation, p_witness) THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            IF p_evidence_id IS NOT NULL THEN
                v_target_eid := p_evidence_id;
            ELSIF p_operation_id IS NOT NULL THEN
                SELECT evidence_id INTO v_target_eid
                  FROM %1$I.reconciliation_pending
                 WHERE installation = p_installation AND operation_id = p_operation_id;
                IF NOT FOUND THEN
                    RETURN NULL;
                END IF;
            ELSE
                RETURN NULL;
            END IF;

            SELECT * INTO v_rep
              FROM %1$I.recovery_reports
             WHERE installation = p_installation AND evidence_id = v_target_eid;
            IF NOT FOUND THEN
                RETURN NULL;
            END IF;

            SELECT * INTO v_pend
              FROM %1$I.reconciliation_pending
             WHERE installation = p_installation AND evidence_id = v_target_eid;

            IF p_operation_id IS NOT NULL AND (v_pend.operation_id IS DISTINCT FROM p_operation_id) THEN
                RETURN NULL;
            END IF;

            v_cons := EXISTS (
                SELECT 1 FROM %1$I.reconciliation_consumed
                 WHERE installation = p_installation AND evidence_id = v_target_eid
            );
            v_cur := %1$I.is_current_report(p_installation, v_target_eid);

            SELECT sequence INTO v_rel_seq
              FROM %2$I.committed_prefix
             WHERE installation = p_installation
               AND kind = 7
               AND (convert_from(substring(frame FROM 87), 'UTF8')::jsonb->>'position')::uuid = v_target_eid
             ORDER BY sequence ASC
             LIMIT 1;

            IF v_pend.operation_id IS NOT NULL THEN
                SELECT coalesce(
                    jsonb_object_agg(step_key, encode(step_value, 'hex')),
                    '{}'::jsonb
                ) INTO v_steps
                  FROM %1$I.reconciliation_steps
                 WHERE installation = p_installation AND operation_id = v_pend.operation_id;
            ELSE
                v_steps := '{}'::jsonb;
            END IF;

            RETURN jsonb_build_object(
                'evidence_id', v_rep.evidence_id,
                'operation_id', v_pend.operation_id,
                'workspace_id', v_rep.workspace_id,
                'site_id', v_pend.site_id,
                'expected_revision', v_pend.expected_revision,
                'hold_generation', v_rep.hold_generation,
                'manifest_digest', v_rep.manifest_digest,
                'participants', v_rep.participants_json,
                'steps', v_steps,
                'consumed', v_cons,
                'current', v_cur,
                'released_at_sequence', v_rel_seq
            );
        END
        $body$;
    $fn$, v_ext, v_base);

    -- Shared read routine 5: live_operation (E-9(b))
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.live_operation(
            p_installation uuid,
            p_witness uuid,
            p_workspace_id uuid
        ) RETURNS jsonb
        LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, %1$I, %2$I, pg_temp AS $body$
        DECLARE
            v_rep record;
            v_pend record;
        BEGIN
            IF NOT %1$I.verify_extension_consistency(p_installation, p_witness) THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;

            FOR v_rep IN
                SELECT evidence_id
                  FROM %1$I.recovery_reports
                 WHERE installation = p_installation AND workspace_id = p_workspace_id
                 ORDER BY recorded_sequence DESC, report_order DESC
            LOOP
                IF %1$I.is_current_report(p_installation, v_rep.evidence_id) THEN
                    SELECT * INTO v_pend
                      FROM %1$I.reconciliation_pending
                     WHERE installation = p_installation AND evidence_id = v_rep.evidence_id;
                    IF FOUND THEN
                        RETURN jsonb_build_object(
                            'evidence_id', v_pend.evidence_id,
                            'operation_id', v_pend.operation_id,
                            'site_id', v_pend.site_id,
                            'expected_revision', v_pend.expected_revision
                        );
                    END IF;
                    RETURN NULL;
                END IF;
            END LOOP;
            RETURN NULL;
        END
        $body$;
    $fn$, v_ext, v_base);

    -- Shared read routine 6: read_cutover (for E-9(a) prefix release classification and E-12 checks)
    EXECUTE format($fn$
        CREATE FUNCTION %1$I.read_cutover(
            p_installation uuid,
            p_witness uuid
        ) RETURNS TABLE (cutover_sequence bigint, cutover_digest bytea)
        LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, %1$I, %2$I, pg_temp AS $body$
        BEGIN
            IF NOT %1$I.verify_extension_consistency(p_installation, p_witness) THEN
                RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
            END IF;
            RETURN QUERY
            SELECT c.cutover_sequence, c.cutover_digest
              FROM %1$I.cutover c
             WHERE c.singleton AND c.installation = p_installation;
        END
        $body$;
    $fn$, v_ext, v_base);

    -- Compute canonical digests of all installed routines and record extension_meta.
    SELECT oid INTO STRICT v_ext_oid FROM pg_catalog.pg_namespace WHERE nspname = v_ext;
    SELECT jsonb_object_agg(
        p.proname || '(' || pg_catalog.pg_get_function_identity_arguments(p.oid) || ')',
        encode(pg_catalog.sha256(convert_to(pg_catalog.pg_get_functiondef(p.oid), 'UTF8')), 'hex')
    ) INTO STRICT v_digests
      FROM pg_catalog.pg_proc p
     WHERE p.pronamespace = v_ext_oid;

    EXECUTE format(
        'INSERT INTO %1$I.extension_meta(singleton, version, base_schema, runtime_role, operator_role, routine_digests) ' ||
        'VALUES (TRUE, 1, $1, $2, $3, $4)',
        v_ext
    ) USING v_base, v_runtime, v_operator, v_digests;

    -- Revoke PUBLIC on every relation and routine before granting exact E-10 rights.
    EXECUTE format('REVOKE ALL ON ALL TABLES IN SCHEMA %1$I FROM PUBLIC, %2$I, %3$I', v_ext, v_runtime, v_operator);
    EXECUTE format('REVOKE ALL ON ALL ROUTINES IN SCHEMA %1$I FROM PUBLIC, %2$I, %3$I', v_ext, v_runtime, v_operator);
    EXECUTE format('GRANT USAGE ON SCHEMA %1$I TO %2$I, %3$I', v_ext, v_runtime, v_operator);

    -- Custody-only routines
    EXECUTE format(
        'GRANT EXECUTE ON FUNCTION %1$I.record_report(uuid,uuid,bytea,uuid,uuid,uuid,uuid,jsonb,bytea,jsonb,text,text), ' ||
        '%1$I.append_registered_migration_pin(uuid,uuid,bytea,bigint,uuid,uuid,bigint,uuid,bytea) TO %2$I',
        v_ext, v_operator
    );

    -- Runtime-only routines
    EXECUTE format(
        'GRANT EXECUTE ON FUNCTION %1$I.begin_reconciliation(uuid,uuid,uuid,uuid,uuid,text,uuid,bigint,uuid), ' ||
        '%1$I.record_step(uuid,uuid,uuid,text,bytea), ' ||
        '%1$I.consume_report(uuid,uuid,uuid,uuid), ' ||
        '%1$I.reconciled_release(uuid,uuid,uuid,uuid,bytea) TO %2$I',
        v_ext, v_runtime
    );

    -- Shared read-only routines (both runtime and operator)
    EXECUTE format(
        'GRANT EXECUTE ON FUNCTION %1$I.find_report(uuid,uuid,uuid), ' ||
        '%1$I.pending_reconciliation(uuid,uuid,uuid), ' ||
        '%1$I.lookup_registered_migration_pin(uuid,uuid,uuid,uuid,bigint), ' ||
        '%1$I.operation_view(uuid,uuid,uuid,uuid), ' ||
        '%1$I.live_operation(uuid,uuid,uuid), ' ||
        '%1$I.read_cutover(uuid,uuid), ' ||
        '%1$I.verify_extension_consistency(uuid,uuid) TO %2$I, %3$I',
        v_ext, v_runtime, v_operator
    );
END
$install$;
