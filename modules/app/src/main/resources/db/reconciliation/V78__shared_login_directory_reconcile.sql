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
-- One locked transaction (#1337 A.1, r3 D1, r4 E1 to E6):
--   0. Lock `public.auth_directory_readiness` FOR UPDATE. Read the Business
--      side: relations of an earlier installation without its link relation hold
--      everything (`missing_prior_business_inventory`) and nobody is bound.
--      A row released more than once at its source (`revision > 1`) needs an
--      accepted decision: its own `decision_*` columns, which the runtime login
--      can not write, describe exactly this release, and the audit row they name
--      says the same (`repair_unaudited`). A staged row whose person or link is
--      gone is settled only by a decision with outcome `source_removed`
--      (`legacy_source_missing`).
--   1. System STAGED rows: a row with no directory reference takes the address
--      and the credential the staged row names (an operator repair may have set
--      them), unless the directory can not hold them, the address is reserved or
--      another row holds one of them; local/bootstrap rows reconcile; an external
--      credential is resolved against the provider's namespace at its current
--      revision (unmapped and disputed rows hold).
--   2. Every STAGED credential named by another owner (another staged row of
--      either side, a row already disputed for it, any binding, or a live person
--      or Business link) is marked CONFLICT_DUPLICATE_CREDENTIAL, on both rows. A
--      Business link is compared by its issuer and subject whatever its status,
--      on a V1 schema and with Business off too: it can only ever be bound under
--      the OIDC namespace equal to its own issuer. This runs before any statement
--      below, or Business V3, gives a binding to either side.
--   3. Business STAGED rows (Business V2 present): the link's V2 provider and
--      its namespace must be a VERIFIED OIDC issuer equal to the link's issuer.
--   4. Remaining System STAGED rows are bound and reconciled, unless a staged
--      Business link can no longer be compared at all.
--   5. Counts: the expected counts are the baseline V78 wrote for the inventory
--      generation and are never overwritten here. A staged legacy row that is
--      missing, or a Business link with neither an inventory row nor its
--      enrollment attempt, holds (`legacy_inventory_missing`). Rows written after
--      cutover are checked by both directions of mapping, not counted.
--   6. CONFLICT_* rows are never moved by this script: only the audited repair
--      (docs/metadata-db.md §7.17) moves them, so a restart alone changes nothing.
--      Persist HELD with the reason, or READY (validating the two NOT VALID
--      CHECKs on public.users), with an append-only audit row either way.
-- =============================================================================

DO $reconcile$
DECLARE
    readiness             RECORD;
    rec                   RECORD;
    provider_rec          RECORD;
    ns_rec                RECORD;
    existing_binding      RECORD;
    chosen_binding_id     UUID;
    new_identity_id       UUID;
    person_identity_id    UUID;
    staged_email          TEXT;
    login_provider        TEXT;
    login_subject         TEXT;
    waiting_rows          BIGINT := 0;
    settled_rows          BIGINT := 0;
    waiting_is_final      BOOLEAN := FALSE;
    business_exists       BOOLEAN;
    business_v2_present   BOOLEAN := FALSE;
    business_v3_present   BOOLEAN := FALSE;
    expected_sys          BIGINT;
    present_sys           BIGINT := 0;
    observed_sys          BIGINT := 0;
    unmatched_sys_users   BIGINT := 0;
    orphan_sys_identities BIGINT := 0;
    expected_biz          BIGINT;
    present_biz           BIGINT := 0;
    observed_biz          BIGINT := 0;
    unaccounted_biz_links BIGINT := 0;
    unmatched_biz_links   BIGINT := 0;
    orphan_biz_bindings   BIGINT := 0;
    unaudited_repairs     BIGINT := 0;
    conflict_rows         BIGINT := 0;
    quarantined_rows      BIGINT := 0;
    disputed_bound        BIGINT := 0;
    inventory_lost        BOOLEAN := FALSE;
    gone_links            UUID[] := '{}';
    missing_sources       BIGINT := 0;
    live_links            TEXT := '';
    next_hold_reason      TEXT := NULL;
BEGIN
    SELECT *
      INTO readiness
      FROM public.auth_directory_readiness
     WHERE singleton_key = 1
       FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'auth_directory_readiness singleton row is missing';
    END IF;

    expected_sys := readiness.expected_system_count;
    expected_biz := readiness.expected_business_count;

    -- A relation put in the place of links that were never inventoried is not the inventory, so it is not read.
    business_exists := (pg_catalog.to_regclass('business_auth.identity_links') IS NOT NULL)
                       AND NOT readiness.business_inventory_missing;
    inventory_lost := NOT business_exists AND (
        readiness.business_inventory_missing
        OR readiness.business_schema_detected
        OR EXISTS (
            SELECT 1
              FROM pg_catalog.pg_class c
              JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
             WHERE n.nspname = 'business_auth'
        )
    );
    IF business_exists THEN
        SELECT EXISTS (
                   SELECT 1 FROM information_schema.columns
                    WHERE table_schema = 'business_auth' AND table_name = 'identity_links' AND column_name = 'provider_id'
               ),
               EXISTS (
                   SELECT 1 FROM information_schema.columns
                    WHERE table_schema = 'business_auth' AND table_name = 'identity_links' AND column_name = 'auth_binding_id'
               )
          INTO business_v2_present, business_v3_present;

        EXECUTE $q$
            SELECT COALESCE(array_agg(inv.source_id), '{}')
              FROM public.auth_directory_inventory inv
             WHERE inv.inventory_generation = $1
               AND inv.source_kind = 'business_identity_link'
               AND NOT EXISTS (SELECT 1 FROM business_auth.identity_links l WHERE l.id = inv.source_id)
        $q$ INTO gone_links USING readiness.inventory_generation;

        SELECT COUNT(*)
          INTO present_biz
          FROM public.auth_directory_inventory
         WHERE inventory_generation = readiness.inventory_generation
           AND source_kind = 'business_identity_link';

        -- A link with no inventory row is admitted only with its enrollment attempt (the only post-cutover writer).
        EXECUTE $q$
            SELECT COUNT(*)
              FROM business_auth.identity_links l
             WHERE NOT EXISTS (
                       SELECT 1 FROM public.auth_directory_inventory inv
                        WHERE inv.inventory_generation = $1
                          AND inv.source_kind = 'business_identity_link'
                          AND inv.source_id = l.id
                   )
        $q$ || CASE
            WHEN business_v3_present
                THEN ' AND NOT EXISTS (SELECT 1 FROM business_auth.identity_link_attempts a WHERE a.link_id = l.id)'
            ELSE ''
        END
        INTO unaccounted_biz_links USING readiness.inventory_generation;

        live_links := $q$
            UNION ALL
            SELECT 'oidc_issuer', l.issuer, l.subject, 'business', l.principal_id
              FROM business_auth.identity_links l
        $q$;
    END IF;

    -- -----------------------------------------------------------------------
    -- 0. A released row must carry its accepted repair decision
    -- -----------------------------------------------------------------------
    SELECT COUNT(*)
      INTO unaudited_repairs
      FROM public.auth_directory_inventory inv
     WHERE inv.inventory_generation = readiness.inventory_generation
       AND inv.revision > 1
       AND (
           inv.decision_revision IS DISTINCT FROM inv.revision
           -- A decision that removes a source which is still there describes something else.
           OR (
               inv.decision_outcome = 'source_removed'
               AND CASE inv.source_kind
                       WHEN 'system_user'
                           THEN EXISTS (SELECT 1 FROM public.users u WHERE u.id = inv.source_id AND u.kind = 'human')
                       ELSE business_exists AND NOT inv.source_id = ANY (gone_links)
                   END
           )
           OR NOT EXISTS (
               SELECT 1
                 FROM public.auth_directory_audit a
                WHERE a.id = inv.decision_audit_id
                  AND a.action = 'directory.repair'
                  AND a.actor_side = 'migration'
                  AND a.details_json ->> 'source_kind' = inv.source_kind
                  AND a.details_json ->> 'source_id' = inv.source_id::text
                  AND a.details_json ->> 'inventory_generation' = inv.inventory_generation::text
                  AND a.details_json ->> 'released_revision' = inv.revision::text
                  AND a.details_json ->> 'previous_disposition' = inv.decision_previous_disposition
                  AND a.details_json ->> 'decision_outcome' = inv.decision_outcome
           )
       );

    IF unaudited_repairs = 0 THEN
        -- The decision removed the source: nothing is left to own a key, and the staged row stays as the record.
        UPDATE public.auth_directory_inventory inv
           SET disposition = 'RECONCILED', conflict_detail = 'source_removed', updated_at = NOW()
         WHERE inv.inventory_generation = readiness.inventory_generation
           AND inv.disposition = 'STAGED'
           AND inv.revision > 1
           AND inv.decision_outcome = 'source_removed'
           AND (inv.source_kind = 'system_user' OR inv.source_id = ANY (gone_links));

        IF business_exists THEN
            -- What a link names now is what is compared and classified.
            EXECUTE $links$
                UPDATE public.auth_directory_inventory inv
                   SET raw_issuer = l.issuer, raw_subject = l.subject, updated_at = NOW()
                  FROM business_auth.identity_links l
                 WHERE inv.inventory_generation = $1
                   AND inv.source_kind = 'business_identity_link'
                   AND inv.disposition = 'STAGED'
                   AND l.id = inv.source_id
                   AND (inv.raw_issuer, inv.raw_subject) IS DISTINCT FROM (l.issuer, l.subject)
            $links$ USING readiness.inventory_generation;
        END IF;

        -- -------------------------------------------------------------------
        -- 1. System STAGED rows: address, then credential namespace
        -- -------------------------------------------------------------------
        LOOP
            waiting_rows := 0;
            settled_rows := 0;
            FOR rec IN
                SELECT inv.source_id, inv.normalized_email AS staged_email, inv.raw_issuer, inv.raw_subject,
                       u.id AS user_id, u.email, u.provider, u.provider_subject, u.is_active, u.auth_identity_id
                  FROM public.auth_directory_inventory inv
                  JOIN public.users u ON u.id = inv.source_id AND u.kind = 'human'
                 WHERE inv.inventory_generation = readiness.inventory_generation
                   AND inv.source_kind = 'system_user'
                   AND inv.disposition = 'STAGED'
                 ORDER BY inv.source_id
            LOOP
                person_identity_id := rec.auth_identity_id;
                -- A person with no directory reference can not be updated while disputed, so the staged row carries the
                -- repaired login; every other person's own row names it.
                login_provider := rec.provider;
                login_subject := rec.provider_subject;
                IF person_identity_id IS NULL THEN
                    login_provider := COALESCE(rec.raw_issuer, rec.provider);
                    login_subject := COALESCE(rec.raw_subject, rec.provider_subject);
                END IF;

                IF login_provider NOT IN ('bootstrap', 'local')
                   AND NOT (btrim(login_subject) <> '' AND char_length(login_subject) <= 512) THEN
                    -- Same predicate as chk_auth_identity_bindings_subject.
                    UPDATE public.auth_directory_inventory
                       SET disposition = 'CONFLICT_UNREPRESENTABLE_CREDENTIAL',
                           conflict_detail = 'subject the directory can not hold', updated_at = NOW()
                     WHERE inventory_generation = readiness.inventory_generation
                       AND source_kind = 'system_user' AND source_id = rec.source_id;
                    CONTINUE;
                END IF;

                IF person_identity_id IS NULL THEN
                    staged_email := lower(btrim(COALESCE(rec.staged_email, rec.email)));
                    IF staged_email = 'system@system.invalid' OR right(staged_email, 13) = '@keys.invalid' THEN
                        UPDATE public.auth_directory_inventory
                           SET disposition = 'CONFLICT_RESERVED_EMAIL', conflict_detail = 'reserved address on a person',
                               updated_at = NOW()
                         WHERE inventory_generation = readiness.inventory_generation
                           AND source_kind = 'system_user' AND source_id = rec.source_id;
                        CONTINUE;
                    END IF;
                    -- Same predicate as chk_auth_identities_email_format.
                    IF NOT (
                        staged_email = lower(btrim(staged_email))
                        AND btrim(staged_email) <> ''
                        AND char_length(staged_email) <= 320
                        AND position('@' IN staged_email) > 1
                        AND position('@' IN substring(staged_email FROM position('@' IN staged_email) + 1)) = 0
                        AND char_length(substring(staged_email FROM position('@' IN staged_email) + 1)) > 0
                        AND staged_email !~ '[[:space:][:cntrl:]]'
                    ) THEN
                        UPDATE public.auth_directory_inventory
                           SET disposition = 'CONFLICT_UNREPRESENTABLE_EMAIL', conflict_detail = 'address the directory can not hold',
                               updated_at = NOW()
                         WHERE inventory_generation = readiness.inventory_generation
                           AND source_kind = 'system_user' AND source_id = rec.source_id;
                        CONTINUE;
                    END IF;
                    -- A repaired login another row already stores would break uq_users_provider_subject.
                    IF EXISTS (
                        SELECT 1 FROM public.users o
                         WHERE o.id <> rec.user_id AND o.provider = login_provider AND o.provider_subject = login_subject
                    ) THEN
                        UPDATE public.auth_directory_inventory
                           SET disposition = 'CONFLICT_DUPLICATE_CREDENTIAL', conflict_detail = 'credential named by another owner',
                               updated_at = NOW()
                         WHERE inventory_generation = readiness.inventory_generation
                           AND source_kind = 'system_user' AND source_id = rec.source_id;
                        CONTINUE;
                    END IF;
                    -- Another person's address, as it is staged when it has no directory row yet, or any directory row.
                    IF EXISTS (
                           SELECT 1
                             FROM public.users o
                             LEFT JOIN public.auth_directory_inventory oi
                               ON oi.inventory_generation = readiness.inventory_generation
                              AND oi.source_kind = 'system_user'
                              AND oi.source_id = o.id
                            WHERE o.kind = 'human'
                              AND o.id <> rec.user_id
                              AND CASE
                                      WHEN o.auth_identity_id IS NULL THEN COALESCE(oi.normalized_email, lower(btrim(o.email)))
                                      ELSE o.email
                                  END = staged_email
                       )
                       OR EXISTS (SELECT 1 FROM public.auth_identities ai WHERE ai.normalized_email = staged_email) THEN
                        UPDATE public.auth_directory_inventory
                           SET disposition = 'CONFLICT_DUPLICATE_EMAIL', conflict_detail = 'address shared after normalization',
                               updated_at = NOW()
                         WHERE inventory_generation = readiness.inventory_generation
                           AND source_kind = 'system_user' AND source_id = rec.source_id;
                        CONTINUE;
                    END IF;
                    -- The address is free by decision, but another person's row still stores it until that row moves to its
                    -- own corrected address: take it on a later pass, whatever order the rows come in.
                    IF EXISTS (SELECT 1 FROM public.users o WHERE o.id <> rec.user_id AND o.email = staged_email) THEN
                        IF waiting_is_final THEN
                            UPDATE public.auth_directory_inventory
                               SET disposition = 'CONFLICT_DUPLICATE_EMAIL', conflict_detail = 'address still stored for another person',
                                   updated_at = NOW()
                             WHERE inventory_generation = readiness.inventory_generation
                               AND source_kind = 'system_user' AND source_id = rec.source_id;
                        ELSE
                            waiting_rows := waiting_rows + 1;
                        END IF;
                        CONTINUE;
                    END IF;
                    settled_rows := settled_rows + 1;
                    new_identity_id := gen_random_uuid();
                    INSERT INTO public.auth_identities (
                        id, normalized_email, side, local_account_id, state, ever_active, generation, revision
                    ) VALUES (
                        new_identity_id, staged_email, 'system', rec.user_id,
                        CASE WHEN rec.is_active THEN 'ACTIVE' ELSE 'DISABLED' END,
                        TRUE, nextval('public.auth_directory_generation_seq'), 1
                    );
                    -- One statement makes the row valid: the login and its directory reference change together.
                    UPDATE public.users
                       SET email = staged_email, provider = login_provider, provider_subject = login_subject,
                           auth_identity_id = new_identity_id, auth_identity_side = 'system', updated_at = NOW()
                     WHERE id = rec.user_id;
                    UPDATE public.auth_directory_inventory
                       SET identity_id = new_identity_id, normalized_email = staged_email, updated_at = NOW()
                     WHERE inventory_generation = readiness.inventory_generation
                       AND source_kind = 'system_user' AND source_id = rec.source_id;
                    person_identity_id := new_identity_id;
                END IF;

                IF login_provider IN ('bootstrap', 'local') THEN
                    UPDATE public.auth_directory_inventory
                       SET identity_id = person_identity_id, disposition = 'RECONCILED', conflict_detail = NULL,
                           updated_at = NOW()
                     WHERE inventory_generation = readiness.inventory_generation
                       AND source_kind = 'system_user' AND source_id = rec.source_id;
                    CONTINUE;
                END IF;

                SELECT p.id, p.revision INTO provider_rec FROM public.auth_providers p WHERE p.registration_id = login_provider;
                IF NOT FOUND THEN
                    UPDATE public.auth_directory_inventory
                       SET identity_id = person_identity_id, raw_issuer = login_provider, raw_subject = login_subject,
                           disposition = 'CONFLICT_UNMAPPED_NAMESPACE', conflict_detail = 'no provider for registration_id',
                           updated_at = NOW()
                     WHERE inventory_generation = readiness.inventory_generation
                       AND source_kind = 'system_user' AND source_id = rec.source_id;
                    CONTINUE;
                END IF;

                SELECT ns.namespace_kind, ns.namespace_value, ns.state, ns.provider_revision
                  INTO ns_rec
                  FROM public.auth_provider_namespaces ns
                 WHERE ns.provider_id = provider_rec.id AND ns.provider_revision = provider_rec.revision;
                IF NOT FOUND OR ns_rec.state <> 'VERIFIED' THEN
                    UPDATE public.auth_directory_inventory
                       SET identity_id = person_identity_id, raw_issuer = login_provider, raw_subject = login_subject,
                           provider_id = provider_rec.id, provider_revision = provider_rec.revision,
                           disposition = CASE
                               WHEN FOUND AND ns_rec.state = 'DISPUTED' THEN 'CONFLICT_DISPUTED_NAMESPACE'
                               ELSE 'CONFLICT_UNMAPPED_NAMESPACE'
                           END,
                           conflict_detail = 'provider namespace not verified',
                           updated_at = NOW()
                     WHERE inventory_generation = readiness.inventory_generation
                       AND source_kind = 'system_user' AND source_id = rec.source_id;
                    CONTINUE;
                END IF;

                UPDATE public.auth_directory_inventory
                   SET identity_id = person_identity_id, raw_issuer = login_provider, raw_subject = login_subject,
                       provider_id = provider_rec.id, provider_revision = ns_rec.provider_revision,
                       namespace_kind = ns_rec.namespace_kind, namespace_value = ns_rec.namespace_value,
                       updated_at = NOW()
                 WHERE inventory_generation = readiness.inventory_generation
                   AND source_kind = 'system_user' AND source_id = rec.source_id;
            END LOOP;
            EXIT WHEN waiting_rows = 0;
            -- No row moved, so nobody will free the address: the waiting rows are disputed instead.
            waiting_is_final := (settled_rows = 0);
        END LOOP;

        -- -------------------------------------------------------------------
        -- 2. A credential another owner names goes to neither (both sides)
        -- -------------------------------------------------------------------
        EXECUTE $compare$
            WITH staged AS (
                -- A Business link can only be bound under the OIDC namespace equal to its issuer, so its own columns are its key.
                SELECT inv.source_kind, inv.source_id, inv.side, inv.owner_id, inv.disposition, inv.raw_issuer,
                       CASE inv.side WHEN 'business' THEN 'oidc_issuer' ELSE inv.namespace_kind END AS namespace_kind,
                       CASE inv.side WHEN 'business' THEN inv.raw_issuer ELSE inv.namespace_value END AS namespace_value,
                       inv.raw_subject AS subject
                  FROM public.auth_directory_inventory inv
                 WHERE inv.inventory_generation = $1
                   AND inv.disposition <> 'RECONCILED'
            ),
            named (namespace_kind, namespace_value, subject, side, owner_id) AS (
                SELECT st.namespace_kind, st.namespace_value, st.subject, st.side, st.owner_id
                  FROM staged st
                 WHERE st.namespace_kind IS NOT NULL
                UNION ALL
                -- A staged person not classified yet (disputed for the address, or gone) still names a credential.
                SELECT ns.namespace_kind, ns.namespace_value, st.subject, st.side, st.owner_id
                  FROM staged st
                  JOIN public.auth_providers p ON p.registration_id = st.raw_issuer
                  JOIN public.auth_provider_namespaces ns
                    ON ns.provider_id = p.id AND ns.provider_revision = p.revision AND ns.state = 'VERIFIED'
                 WHERE st.side = 'system'
                   AND st.namespace_kind IS NULL
                UNION ALL
                SELECT b.namespace_kind, b.namespace_value, b.subject, b.side, b.local_account_id
                  FROM public.auth_identity_bindings b
                UNION ALL
                SELECT ns.namespace_kind, ns.namespace_value, u.provider_subject, 'system', u.id
                  FROM public.users u
                  JOIN public.auth_providers p ON p.registration_id = u.provider
                  JOIN public.auth_provider_namespaces ns
                    ON ns.provider_id = p.id AND ns.provider_revision = p.revision AND ns.state = 'VERIFIED'
                 WHERE u.kind = 'human'
        $compare$ || live_links || $compare$
            )
            UPDATE public.auth_directory_inventory inv
               SET disposition = 'CONFLICT_DUPLICATE_CREDENTIAL',
                   conflict_detail = 'credential named by another owner',
                   updated_at = NOW()
              FROM staged st
             WHERE inv.inventory_generation = $1
               AND inv.source_kind = st.source_kind
               AND inv.source_id = st.source_id
               AND st.disposition = 'STAGED'
               AND EXISTS (
                   SELECT 1
                     FROM named k
                    WHERE k.namespace_kind = st.namespace_kind
                      AND k.namespace_value = st.namespace_value
                      AND k.subject = st.subject
                      AND (k.side <> st.side OR k.owner_id <> st.owner_id)
               )
        $compare$ USING readiness.inventory_generation;

        -- -------------------------------------------------------------------
        -- 3. Business STAGED rows: the link's V2 provider and its namespace
        -- -------------------------------------------------------------------
        IF business_v2_present THEN
            FOR rec IN EXECUTE $links$
                SELECT inv.source_id, l.provider_id, l.issuer, l.subject, p.revision AS provider_revision
                  FROM public.auth_directory_inventory inv
                  JOIN business_auth.identity_links l ON l.id = inv.source_id
                  LEFT JOIN public.auth_providers p ON p.id = l.provider_id
                 WHERE inv.inventory_generation = $1
                   AND inv.source_kind = 'business_identity_link'
                   AND inv.disposition = 'STAGED'
                 ORDER BY inv.source_id
            $links$ USING readiness.inventory_generation
            LOOP
                SELECT ns.namespace_kind, ns.namespace_value, ns.state, ns.provider_revision
                  INTO ns_rec
                  FROM public.auth_provider_namespaces ns
                 WHERE ns.provider_id = rec.provider_id AND ns.provider_revision = rec.provider_revision;
                IF NOT FOUND OR ns_rec.state <> 'VERIFIED' OR ns_rec.namespace_kind <> 'oidc_issuer'
                   OR ns_rec.namespace_value <> rec.issuer THEN
                    UPDATE public.auth_directory_inventory
                       SET provider_id = rec.provider_id, provider_revision = rec.provider_revision,
                           raw_issuer = rec.issuer, raw_subject = rec.subject,
                           disposition = CASE
                               WHEN FOUND AND ns_rec.state = 'DISPUTED' THEN 'CONFLICT_DISPUTED_NAMESPACE'
                               ELSE 'CONFLICT_UNMAPPED_NAMESPACE'
                           END,
                           conflict_detail = 'provider namespace not verified for the link issuer',
                           updated_at = NOW()
                     WHERE inventory_generation = readiness.inventory_generation
                       AND source_kind = 'business_identity_link' AND source_id = rec.source_id;
                    CONTINUE;
                END IF;
                UPDATE public.auth_directory_inventory
                   SET provider_id = rec.provider_id, provider_revision = ns_rec.provider_revision,
                       namespace_kind = ns_rec.namespace_kind, namespace_value = ns_rec.namespace_value,
                       raw_issuer = rec.issuer, raw_subject = rec.subject,
                       updated_at = NOW()
                 WHERE inventory_generation = readiness.inventory_generation
                   AND source_kind = 'business_identity_link' AND source_id = rec.source_id;
            END LOOP;
        END IF;

        -- -------------------------------------------------------------------
        -- 4. Bind the remaining System STAGED rows, unless an earlier Business link can no longer be compared: the
        --    inventory is lost, or a staged link is neither staged nor live any more
        -- -------------------------------------------------------------------
        FOR rec IN
            SELECT inv.source_id, inv.identity_id, inv.provider_id, inv.provider_revision, inv.namespace_kind,
                   inv.namespace_value, inv.raw_subject, u.is_active
              FROM public.auth_directory_inventory inv
              JOIN public.users u ON u.id = inv.source_id
             WHERE inv.inventory_generation = readiness.inventory_generation
               AND inv.source_kind = 'system_user'
               AND inv.disposition = 'STAGED'
               AND inv.namespace_kind IS NOT NULL
               AND NOT inventory_lost
               AND present_biz + unaccounted_biz_links >= expected_biz
             ORDER BY inv.source_id
        LOOP
            SELECT b.id, b.side, b.local_account_id
              INTO existing_binding
              FROM public.auth_identity_bindings b
             WHERE b.namespace_kind = rec.namespace_kind
               AND b.namespace_value = rec.namespace_value
               AND b.subject = rec.raw_subject;
            IF FOUND THEN
                chosen_binding_id := existing_binding.id;
            ELSE
                chosen_binding_id := gen_random_uuid();
                INSERT INTO public.auth_identity_bindings (
                    id, identity_id, side, local_account_id,
                    provider_id, provider_revision, namespace_kind, namespace_value, subject,
                    state, ever_active, generation, revision
                ) VALUES (
                    chosen_binding_id, rec.identity_id, 'system', rec.source_id,
                    rec.provider_id, rec.provider_revision, rec.namespace_kind, rec.namespace_value, rec.raw_subject,
                    CASE WHEN rec.is_active THEN 'ACTIVE' ELSE 'DISABLED' END,
                    TRUE, nextval('public.auth_directory_generation_seq'), 1
                );
            END IF;
            UPDATE public.auth_directory_inventory
               SET binding_id = chosen_binding_id, disposition = 'RECONCILED', conflict_detail = NULL, updated_at = NOW()
             WHERE inventory_generation = readiness.inventory_generation
               AND source_kind = 'system_user' AND source_id = rec.source_id;
        END LOOP;
    END IF;

    -- -----------------------------------------------------------------------
    -- 5. Counts against the baseline, and both directions of mapping
    -- -----------------------------------------------------------------------
    SELECT COUNT(*), COUNT(*) FILTER (WHERE disposition = 'RECONCILED')
      INTO present_sys, observed_sys
      FROM public.auth_directory_inventory
     WHERE inventory_generation = readiness.inventory_generation
       AND source_kind = 'system_user';

    -- users -> identities, leaving out a disputed person (counted as a conflict).
    SELECT COUNT(*)
      INTO unmatched_sys_users
      FROM public.users u
      LEFT JOIN public.auth_identities ai
        ON ai.id = u.auth_identity_id
       AND ai.side = 'system'
       AND ai.local_account_id = u.id
       AND ai.normalized_email = u.email
     WHERE u.kind = 'human'
       AND ai.id IS NULL
       AND NOT EXISTS (
           SELECT 1 FROM public.auth_directory_inventory inv
            WHERE inv.inventory_generation = readiness.inventory_generation
              AND inv.source_kind = 'system_user'
              AND inv.source_id = u.id
              AND inv.disposition LIKE 'CONFLICT\_%'
       );

    -- identities -> users.
    SELECT COUNT(*)
      INTO orphan_sys_identities
      FROM public.auth_identities ai
     WHERE ai.side = 'system'
       AND NOT EXISTS (SELECT 1 FROM public.users u WHERE u.auth_identity_id = ai.id AND u.id = ai.local_account_id);

    IF business_exists THEN
        SELECT COUNT(*) FILTER (WHERE disposition IN ('RECONCILED', 'QUARANTINED_NO_EMAIL'))
          INTO observed_biz
          FROM public.auth_directory_inventory
         WHERE inventory_generation = readiness.inventory_generation
           AND source_kind = 'business_identity_link';

        IF business_v3_present THEN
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

            EXECUTE $q$
                SELECT COUNT(*)
                  FROM public.auth_identity_bindings b
                 WHERE b.side = 'business'
                   AND NOT EXISTS (SELECT 1 FROM business_auth.identity_links l WHERE l.auth_binding_id = b.id)
            $q$ INTO orphan_biz_bindings;
        END IF;
    END IF;

    -- A row that is not settled and whose person or link is gone: a partial restore, or a writer that was not drained.
    SELECT COUNT(*)
      INTO missing_sources
      FROM public.auth_directory_inventory inv
     WHERE inv.inventory_generation = readiness.inventory_generation
       AND (inv.disposition = 'STAGED' OR inv.disposition LIKE 'CONFLICT\_%')
       AND CASE inv.source_kind
               WHEN 'system_user'
                   THEN NOT EXISTS (SELECT 1 FROM public.users u WHERE u.id = inv.source_id AND u.kind = 'human')
               ELSE inv.source_id = ANY (gone_links)
           END;

    SELECT COUNT(*)
      INTO conflict_rows
      FROM public.auth_directory_inventory
     WHERE inventory_generation = readiness.inventory_generation
       AND disposition LIKE 'CONFLICT\_%';

    SELECT COUNT(*) INTO quarantined_rows FROM public.auth_identity_bindings WHERE state = 'QUARANTINED';

    SELECT COUNT(*)
      INTO disputed_bound
      FROM public.auth_identity_bindings b
      LEFT JOIN public.auth_provider_namespaces ns
        ON ns.provider_id = b.provider_id
       AND ns.provider_revision = b.provider_revision
     WHERE b.state IN ('PENDING', 'ACTIVE')
       AND (ns.provider_id IS NULL OR ns.state <> 'VERIFIED');

    next_hold_reason :=
        CASE
            WHEN inventory_lost THEN 'missing_prior_business_inventory'
            WHEN unaudited_repairs > 0 THEN 'repair_unaudited'
            WHEN missing_sources > 0 THEN 'legacy_source_missing'
            WHEN conflict_rows > 0 THEN 'inventory_conflicts_outstanding'
            WHEN present_sys <> expected_sys OR (business_exists AND present_biz <> expected_biz)
                 OR unaccounted_biz_links > 0 THEN 'legacy_inventory_missing'
            WHEN business_exists AND NOT business_v3_present THEN 'business_schema_unreconciled'
            WHEN disputed_bound > 0 THEN 'disputed_provider_namespace'
            WHEN unmatched_sys_users > 0 OR orphan_sys_identities > 0 OR observed_sys <> expected_sys
                THEN 'system_inventory_count_mismatch'
            WHEN unmatched_biz_links > 0 OR orphan_biz_bindings > 0 THEN 'business_bindings_unmatched'
            WHEN observed_biz <> expected_biz THEN 'business_inventory_count_mismatch'
            ELSE NULL
        END;

    -- -----------------------------------------------------------------------
    -- 6. Commit HELD or READY and record append-only audit row
    -- -----------------------------------------------------------------------
    IF next_hold_reason IS NOT NULL THEN
        UPDATE public.auth_directory_readiness
           SET phase = 'HELD',
               checkpoint = 'reconciliation_held',
               observed_system_count = observed_sys,
               observed_business_count = observed_biz,
               outstanding_conflicts = unaudited_repairs + missing_sources + conflict_rows + disputed_bound + unmatched_sys_users
                                       + orphan_sys_identities + unaccounted_biz_links + unmatched_biz_links
                                       + orphan_biz_bindings,
               quarantined_count = quarantined_rows,
               business_schema_detected = (business_exists OR inventory_lost OR readiness.business_schema_detected),
               hold_reason = next_hold_reason,
               revision = revision + 1,
               updated_at = NOW()
         WHERE singleton_key = 1;
    ELSE
        -- Every person now has a directory reference and no reserved address: the NOT VALID CHECKs hold for every row.
        IF EXISTS (
            SELECT 1 FROM pg_catalog.pg_constraint
             WHERE conrelid = 'public.users'::regclass
               AND conname IN ('chk_users_human_auth_identity', 'chk_users_human_reserved_email')
               AND NOT convalidated
        ) THEN
            EXECUTE 'ALTER TABLE public.users VALIDATE CONSTRAINT chk_users_human_auth_identity';
            EXECUTE 'ALTER TABLE public.users VALIDATE CONSTRAINT chk_users_human_reserved_email';
        END IF;

        UPDATE public.auth_directory_readiness
           SET phase = 'READY',
               checkpoint = 'finalized_ready',
               observed_system_count = observed_sys,
               observed_business_count = observed_biz,
               outstanding_conflicts = 0,
               quarantined_count = quarantined_rows,
               business_schema_detected = (business_exists OR inventory_lost OR readiness.business_schema_detected),
               hold_reason = NULL,
               revision = revision + 1,
               updated_at = NOW()
         WHERE singleton_key = 1;
    END IF;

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
        CASE WHEN next_hold_reason IS NULL THEN 'READY' ELSE 'HELD' END,
        COALESCE(next_hold_reason, 'finalized_ready'),
        jsonb_build_object(
            'expected_system', expected_sys,
            'present_system', present_sys,
            'observed_system', observed_sys,
            'expected_business', expected_biz,
            'present_business', present_biz,
            'observed_business', observed_biz,
            'conflicts', conflict_rows,
            'missing_sources', missing_sources,
            'business_inventory_lost', inventory_lost,
            'unaccounted_business_links', unaccounted_biz_links,
            'quarantined', quarantined_rows
        )
    );
END
$reconcile$;
