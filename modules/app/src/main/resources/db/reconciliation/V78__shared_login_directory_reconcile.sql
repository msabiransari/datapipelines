-- =============================================================================
-- Privileged idempotent reconciliation & finalization for V78 (#1337)
--
-- Executed ONLY by the database-owning migration login (`dp_migrator`) with
-- writers drained/excluded (at startup by `MetadataLoginGuard`, or offline by
-- an operator during repair / restart recovery per `docs/metadata-db.md`).
-- The runtime login holds SELECT only on `public.auth_directory_readiness` and
-- `public.auth_directory_inventory`, so it can never run this script or release
-- a HELD readiness row.
--
-- Checks performed in ONE locked transaction before transitioning to READY:
--   1. Lock `public.auth_directory_readiness` FOR UPDATE.
--   2. Reconcile any STAGED legacy human `public.users` external bindings
--      against `public.auth_providers` and `public.auth_provider_namespaces`.
--   3. Verify bidirectional counts between `public.users` (kind = 'human') and
--      `public.auth_identities` (side = 'system'), and verify all System active
--      external bindings match `public.auth_identity_bindings`.
--   4. If `business_auth.identity_links` exists:
--        - Require V3 (`auth_binding_id` column present).
--        - Verify every Business link has a matching `public.auth_identity_bindings`
--          row and every inventory row is reconciled (`RECONCILED` or
--          `QUARANTINED_NO_EMAIL`).
--      If `business_auth.identity_links` does NOT exist:
--        - If `business_schema_detected` was previously TRUE (prior Business
--          schema removed without proven complete inventory), retain HELD.
--        - On fresh standalone (never had Business), record empty Business
--          inventory (`expected_business_count = 0, observed_business_count = 0`).
--   5. Refuse READY if any `CONFLICT_*` inventory row exists, if any bound
--      provider has a DISPUTED/QUARANTINED/missing namespace, or if counts
--      disagree in either direction. Persist HELD with exact conflict count and
--      reason; otherwise transition to READY and write an append-only audit row.
-- =============================================================================

DO $reconcile$
DECLARE
    readiness              RECORD;
    user_rec               RECORD;
    provider_rec           RECORD;
    ns_rec                 RECORD;
    existing_binding       RECORD;
    chosen_binding_id      UUID;
    business_exists        BOOLEAN;
    business_v3_present    BOOLEAN := FALSE;
    expected_sys           BIGINT := 0;
    observed_sys           BIGINT := 0;
    system_identities      BIGINT := 0;
    unmatched_sys_users    BIGINT := 0;
    expected_biz           BIGINT := 0;
    observed_biz           BIGINT := 0;
    unmatched_biz_links    BIGINT := 0;
    biz_binding_rows       BIGINT := 0;
    orphan_biz_bindings    BIGINT := 0;
    conflict_rows          BIGINT := 0;
    quarantined_rows       BIGINT := 0;
    disputed_bound         BIGINT := 0;
    next_hold_reason       TEXT := NULL;
BEGIN
    SELECT *
      INTO readiness
      FROM public.auth_directory_readiness
     WHERE singleton_key = 1
       FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'auth_directory_readiness singleton row is missing';
    END IF;

    -- -----------------------------------------------------------------------
    -- 1. Reconcile staged human public.users external provider credentials
    -- -----------------------------------------------------------------------
    FOR user_rec IN
        SELECT u.id, u.email, u.provider, u.provider_subject, u.is_active, u.auth_identity_id
          FROM public.users u
         WHERE u.kind = 'human'
           -- A restart repeats this script: users already reconciled to their current credential need no second write.
           AND NOT EXISTS (
               SELECT 1
                 FROM public.auth_directory_inventory inv
                 LEFT JOIN public.auth_identity_bindings b ON b.id = inv.binding_id
                WHERE inv.inventory_generation = readiness.inventory_generation
                  AND inv.source_kind = 'system_user'
                  AND inv.source_id = u.id
                  AND inv.disposition = 'RECONCILED'
                  AND (
                      u.provider IN ('bootstrap', 'local')
                      OR (b.side = 'system' AND b.local_account_id = u.id AND b.subject = u.provider_subject)
                  )
           )
         ORDER BY u.created_at ASC, u.id ASC
    LOOP
        INSERT INTO public.auth_directory_inventory (
            inventory_generation, source_kind, source_id, side, owner_id,
            normalized_email, raw_issuer, raw_subject, identity_id, disposition
        ) VALUES (
            readiness.inventory_generation,
            'system_user',
            user_rec.id,
            'system',
            user_rec.id,
            user_rec.email,
            user_rec.provider,
            user_rec.provider_subject,
            user_rec.auth_identity_id,
            CASE WHEN user_rec.provider IN ('bootstrap', 'local') THEN 'RECONCILED' ELSE 'STAGED' END
        )
        ON CONFLICT (inventory_generation, source_kind, source_id) DO NOTHING;

        IF user_rec.provider IN ('bootstrap', 'local') THEN
            UPDATE public.auth_directory_inventory
               SET identity_id = user_rec.auth_identity_id,
                   disposition = 'RECONCILED',
                   conflict_detail = NULL,
                   updated_at = NOW()
             WHERE inventory_generation = readiness.inventory_generation
               AND source_kind = 'system_user'
               AND source_id = user_rec.id;
            CONTINUE;
        END IF;

        -- External System credential: resolve provider by registration_id and verified namespace.
        SELECT p.id, p.revision
          INTO provider_rec
          FROM public.auth_providers p
         WHERE p.registration_id = user_rec.provider;

        IF NOT FOUND THEN
            UPDATE public.auth_directory_inventory
               SET identity_id = user_rec.auth_identity_id,
                   disposition = 'CONFLICT_UNMAPPED_NAMESPACE',
                   conflict_detail = 'no provider for registration_id',
                   updated_at = NOW()
             WHERE inventory_generation = readiness.inventory_generation
               AND source_kind = 'system_user'
               AND source_id = user_rec.id;
            CONTINUE;
        END IF;

        SELECT ns.namespace_kind, ns.namespace_value, ns.state, ns.provider_revision
          INTO ns_rec
          FROM public.auth_provider_namespaces ns
         WHERE ns.provider_id = provider_rec.id
           AND ns.provider_revision = provider_rec.revision;

        IF NOT FOUND OR ns_rec.state <> 'VERIFIED' THEN
            UPDATE public.auth_directory_inventory
               SET identity_id = user_rec.auth_identity_id,
                   provider_id = provider_rec.id,
                   provider_revision = provider_rec.revision,
                   disposition = CASE
                       WHEN FOUND AND ns_rec.state = 'DISPUTED' THEN 'CONFLICT_DISPUTED_NAMESPACE'
                       ELSE 'CONFLICT_UNMAPPED_NAMESPACE'
                   END,
                   conflict_detail = 'provider namespace not verified',
                   updated_at = NOW()
             WHERE inventory_generation = readiness.inventory_generation
               AND source_kind = 'system_user'
               AND source_id = user_rec.id;
            CONTINUE;
        END IF;

        -- Two people with one credential (two registrations of one provider): neither gets it until an operator decides,
        -- so the order of the rows never picks the owner.
        IF EXISTS (
            SELECT 1
              FROM public.users o
              JOIN public.auth_providers op ON op.registration_id = o.provider
              JOIN public.auth_provider_namespaces ons
                ON ons.provider_id = op.id
               AND ons.provider_revision = op.revision
               AND ons.state = 'VERIFIED'
             WHERE o.kind = 'human'
               AND o.id <> user_rec.id
               AND o.provider_subject = user_rec.provider_subject
               AND ons.namespace_kind = ns_rec.namespace_kind
               AND ons.namespace_value = ns_rec.namespace_value
        ) THEN
            UPDATE public.auth_directory_inventory
               SET identity_id = user_rec.auth_identity_id,
                   provider_id = provider_rec.id,
                   provider_revision = ns_rec.provider_revision,
                   namespace_kind = ns_rec.namespace_kind,
                   namespace_value = ns_rec.namespace_value,
                   disposition = 'CONFLICT_DUPLICATE_CREDENTIAL',
                   conflict_detail = 'credential named by two accounts',
                   updated_at = NOW()
             WHERE inventory_generation = readiness.inventory_generation
               AND source_kind = 'system_user'
               AND source_id = user_rec.id;
            CONTINUE;
        END IF;

        SELECT b.id, b.side, b.local_account_id
          INTO existing_binding
          FROM public.auth_identity_bindings b
         WHERE b.namespace_kind = ns_rec.namespace_kind
           AND b.namespace_value = ns_rec.namespace_value
           AND b.subject = user_rec.provider_subject;

        IF FOUND THEN
            IF existing_binding.side <> 'system' OR existing_binding.local_account_id <> user_rec.id THEN
                UPDATE public.auth_directory_inventory
                   SET identity_id = user_rec.auth_identity_id,
                       provider_id = provider_rec.id,
                       provider_revision = ns_rec.provider_revision,
                       namespace_kind = ns_rec.namespace_kind,
                       namespace_value = ns_rec.namespace_value,
                       disposition = 'CONFLICT_DUPLICATE_CREDENTIAL',
                       conflict_detail = 'credential claimed by another owner',
                       updated_at = NOW()
                 WHERE inventory_generation = readiness.inventory_generation
                   AND source_kind = 'system_user'
                   AND source_id = user_rec.id;
                CONTINUE;
            END IF;
            chosen_binding_id := existing_binding.id;
        ELSE
            chosen_binding_id := gen_random_uuid();
            INSERT INTO public.auth_identity_bindings (
                id, identity_id, side, local_account_id,
                provider_id, provider_revision, namespace_kind, namespace_value, subject,
                state, ever_active, generation, revision
            ) VALUES (
                chosen_binding_id,
                user_rec.auth_identity_id,
                'system',
                user_rec.id,
                provider_rec.id,
                ns_rec.provider_revision,
                ns_rec.namespace_kind,
                ns_rec.namespace_value,
                user_rec.provider_subject,
                CASE WHEN user_rec.is_active THEN 'ACTIVE' ELSE 'DISABLED' END,
                TRUE,
                nextval('public.auth_directory_generation_seq'),
                1
            );
        END IF;

        UPDATE public.auth_directory_inventory
           SET identity_id = user_rec.auth_identity_id,
               provider_id = provider_rec.id,
               provider_revision = ns_rec.provider_revision,
               namespace_kind = ns_rec.namespace_kind,
               namespace_value = ns_rec.namespace_value,
               binding_id = chosen_binding_id,
               disposition = 'RECONCILED',
               conflict_detail = NULL,
               updated_at = NOW()
         WHERE inventory_generation = readiness.inventory_generation
           AND source_kind = 'system_user'
           AND source_id = user_rec.id;
    END LOOP;

    -- -----------------------------------------------------------------------
    -- 2. Bidirectional count and integrity checks for System
    -- -----------------------------------------------------------------------
    SELECT COUNT(*) INTO expected_sys FROM public.users WHERE kind = 'human';
    SELECT COUNT(*) INTO system_identities FROM public.auth_identities WHERE side = 'system';
    SELECT COUNT(*)
      INTO unmatched_sys_users
      FROM public.users u
      LEFT JOIN public.auth_identities ai
        ON ai.id = u.auth_identity_id
       AND ai.side = 'system'
       AND ai.local_account_id = u.id
       AND ai.normalized_email = u.email
     WHERE u.kind = 'human'
       AND ai.id IS NULL;

    SELECT COUNT(*)
      INTO observed_sys
      FROM public.auth_directory_inventory
     WHERE inventory_generation = readiness.inventory_generation
       AND source_kind = 'system_user'
       AND disposition = 'RECONCILED';

    -- -----------------------------------------------------------------------
    -- 3. Business schema and inventory verification
    -- -----------------------------------------------------------------------
    business_exists := (pg_catalog.to_regclass('business_auth.identity_links') IS NOT NULL);

    IF business_exists THEN
        SELECT EXISTS (
            SELECT 1
              FROM information_schema.columns
             WHERE table_schema = 'business_auth'
               AND table_name = 'identity_links'
               AND column_name = 'auth_binding_id'
        ) INTO business_v3_present;

        IF NOT business_v3_present THEN
            EXECUTE 'SELECT COUNT(*) FROM business_auth.identity_links' INTO expected_biz;
            observed_biz := 0;
            next_hold_reason := 'business_schema_unreconciled';
        ELSE
            EXECUTE 'SELECT COUNT(*) FROM business_auth.identity_links' INTO expected_biz;
            EXECUTE $q$
                SELECT COUNT(*)
                  FROM business_auth.identity_links l
                  LEFT JOIN public.auth_identity_bindings b
                    ON b.id = l.auth_binding_id
                   AND b.side = 'business'
                   AND b.local_account_id = l.principal_id
                   AND b.namespace_kind = l.namespace_kind
                   AND b.namespace_value = l.issuer
                   AND b.subject = l.subject
                 WHERE b.id IS NULL
            $q$ INTO unmatched_biz_links;

            SELECT COUNT(*)
              INTO biz_binding_rows
              FROM public.auth_identity_bindings
             WHERE side = 'business';

            SELECT COUNT(*)
              INTO observed_biz
              FROM public.auth_directory_inventory
             WHERE inventory_generation = readiness.inventory_generation
               AND source_kind = 'business_identity_link'
               AND disposition IN ('RECONCILED', 'QUARANTINED_NO_EMAIL');

            -- For newly created links added post-cutover via the guarded writer (not part of legacy inventory),
            -- all links still have matching bindings and zero unmatched links.
            IF observed_biz < expected_biz AND unmatched_biz_links = 0 THEN
                -- Count links that are either reconciled in inventory or bound via guarded runtime writes.
                EXECUTE $q2$
                    SELECT COUNT(*)
                      FROM business_auth.identity_links l
                      JOIN public.auth_identity_bindings b
                        ON b.id = l.auth_binding_id
                       AND b.side = 'business'
                       AND b.local_account_id = l.principal_id
                $q2$ INTO observed_biz;
            END IF;

            -- The other direction: every shared Business binding is carried by exactly one Business link.
            EXECUTE $q3$
                SELECT COUNT(*)
                  FROM public.auth_identity_bindings b
                 WHERE b.side = 'business'
                   AND NOT EXISTS (SELECT 1 FROM business_auth.identity_links l WHERE l.auth_binding_id = b.id)
            $q3$ INTO orphan_biz_bindings;

            IF unmatched_biz_links > 0 OR orphan_biz_bindings > 0 THEN
                next_hold_reason := 'business_bindings_unmatched';
            ELSIF biz_binding_rows < expected_biz THEN
                next_hold_reason := 'business_binding_count_mismatch';
            END IF;
        END IF;
    ELSE
        IF readiness.business_schema_detected THEN
            expected_biz := readiness.expected_business_count;
            observed_biz := 0;
            next_hold_reason := 'missing_prior_business_inventory';
        ELSE
            expected_biz := 0;
            observed_biz := 0;
        END IF;
    END IF;

    -- -----------------------------------------------------------------------
    -- 4. Conflicts, quarantined count, and disputed namespaces
    -- -----------------------------------------------------------------------
    SELECT COUNT(*)
      INTO conflict_rows
      FROM public.auth_directory_inventory
     WHERE inventory_generation = readiness.inventory_generation
       AND disposition LIKE 'CONFLICT_%';

    SELECT COUNT(*)
      INTO quarantined_rows
      FROM public.auth_identity_bindings
     WHERE state = 'QUARANTINED';

    SELECT COUNT(*)
      INTO disputed_bound
      FROM public.auth_identity_bindings b
      LEFT JOIN public.auth_provider_namespaces ns
        ON ns.provider_id = b.provider_id
       AND ns.provider_revision = b.provider_revision
     WHERE b.state IN ('PENDING', 'ACTIVE')
       AND (ns.provider_id IS NULL OR ns.state <> 'VERIFIED');

    IF next_hold_reason IS NULL THEN
        IF conflict_rows > 0 THEN
            next_hold_reason := 'inventory_conflicts_outstanding';
        ELSIF disputed_bound > 0 THEN
            next_hold_reason := 'disputed_provider_namespace';
        ELSIF unmatched_sys_users > 0 OR expected_sys <> observed_sys OR system_identities < expected_sys THEN
            next_hold_reason := 'system_inventory_count_mismatch';
        ELSIF expected_biz <> observed_biz THEN
            next_hold_reason := 'business_inventory_count_mismatch';
        END IF;
    END IF;

    -- -----------------------------------------------------------------------
    -- 5. Commit HELD or READY and record append-only audit row
    -- -----------------------------------------------------------------------
    IF next_hold_reason IS NOT NULL THEN
        UPDATE public.auth_directory_readiness
           SET phase = 'HELD',
               checkpoint = 'reconciliation_held',
               expected_system_count = expected_sys,
               observed_system_count = observed_sys,
               expected_business_count = expected_biz,
               observed_business_count = observed_biz,
               outstanding_conflicts = conflict_rows + disputed_bound + unmatched_sys_users + unmatched_biz_links
                                       + orphan_biz_bindings,
               quarantined_count = quarantined_rows,
               business_schema_detected = (business_exists OR readiness.business_schema_detected),
               hold_reason = next_hold_reason,
               revision = revision + 1,
               updated_at = NOW()
         WHERE singleton_key = 1;

        INSERT INTO public.auth_directory_audit (
            id, correlation_id, actor_side, actor_id, action,
            before_revision, after_revision, outcome, reason_code, details_json
        ) VALUES (
            gen_random_uuid(),
            gen_random_uuid(),
            'migration',
            current_user,
            'directory.reconciliation',
            readiness.revision,
            readiness.revision + 1,
            'HELD',
            next_hold_reason,
            jsonb_build_object(
                'expected_system', expected_sys,
                'observed_system', observed_sys,
                'expected_business', expected_biz,
                'observed_business', observed_biz,
                'conflicts', conflict_rows + disputed_bound,
                'quarantined', quarantined_rows
            )
        );
    ELSE
        UPDATE public.auth_directory_readiness
           SET phase = 'READY',
               checkpoint = 'finalized_ready',
               expected_system_count = expected_sys,
               observed_system_count = observed_sys,
               expected_business_count = expected_biz,
               observed_business_count = observed_biz,
               outstanding_conflicts = 0,
               quarantined_count = quarantined_rows,
               business_schema_detected = (business_exists OR readiness.business_schema_detected),
               hold_reason = NULL,
               revision = revision + 1,
               updated_at = NOW()
         WHERE singleton_key = 1;

        INSERT INTO public.auth_directory_audit (
            id, correlation_id, actor_side, actor_id, action,
            before_revision, after_revision, outcome, reason_code, details_json
        ) VALUES (
            gen_random_uuid(),
            gen_random_uuid(),
            'migration',
            current_user,
            'directory.reconciliation',
            readiness.revision,
            readiness.revision + 1,
            'READY',
            'finalized_ready',
            jsonb_build_object(
                'expected_system', expected_sys,
                'observed_system', observed_sys,
                'expected_business', expected_biz,
                'observed_business', observed_biz,
                'quarantined', quarantined_rows
            )
        );
    END IF;
END
$reconcile$;
