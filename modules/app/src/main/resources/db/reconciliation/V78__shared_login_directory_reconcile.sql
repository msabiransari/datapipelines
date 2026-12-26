-- =============================================================================
-- Privileged idempotent reconciliation & finalization for V78 (#1337)
--
-- Executed ONLY by the database-owning migration login (`dp_migrator`) with
-- writers drained/excluded (at startup by `MetadataLoginGuard`, or offline by
-- an operator during repair / restart recovery per `docs/metadata-db.md`).
-- The runtime login holds SELECT only on `public.auth_directory_readiness`,
-- `public.auth_directory_inventory` and `public.auth_directory_legacy_registrations`,
-- so it can never run this script, write the legacy registration record, or
-- release a HELD readiness row.
--
-- One locked transaction (#1337 A.1, r3 D1, r4 E1 to E6, r16 W1 to W3, r17 X1 to X3):
--   0. Lock `public.auth_directory_readiness` FOR UPDATE and read the inventory
--      facts. The registry is copied into `public.auth_directory_legacy_registrations`
--      (`source = 'cutover'`: every provider whose namespace at its current
--      revision is `VERIFIED`, never `bootstrap` or `local`) in exactly one
--      situation: `checkpoint = 'v78_staged'` (which only V78 writes; the guard
--      keeps it) and nothing in the database shows that a pass ever committed
--      (`cutover_contradicted`: a `directory.reconciliation` or runtime audit row,
--      a `cutover` record row, any binding, a Business identity, a staged row with
--      a binding, namespace or judged provider, Business V3's columns). Nothing
--      absent ever permits the copy. `v78_staged` with any such trace is a
--      contradiction: this pass copies nothing, classifies and binds nothing,
--      leaves the checkpoint at `v78_staged` and holds
--      (`cutover_state_contradicted`, before every other reason) on every start
--      until the complete installation is restored. On every other checkpoint the
--      registry is never copied; only operator block H appends, and an operator
--      row counts only with the block H audit row it names (`repair_unaudited`
--      otherwise). Read the Business
--      side: relations of an earlier installation without its link relation hold
--      everything (`missing_prior_business_inventory`) and nobody is bound.
--      A row released more than once at its source (`revision > 1`) needs an
--      accepted decision: its own `decision_*` columns, which the runtime login
--      can not write, describe exactly this release, and the audit row they name
--      says the same (`repair_unaudited`). A staged row whose person or link is
--      gone, settled before or not, is settled only by a decision with outcome
--      `source_removed` (`legacy_source_missing`).
--      The staged `raw_issuer` and `raw_subject` are the checkpoint's observation
--      on both sides and no step writes them (r11 D4, r13 M2), and neither does any
--      step or repair write the witnessed pair kept beside them (r14 N1). A link, or a person
--      with a directory reference, whose live row names another credential than its
--      staged row (or than the row's accepted repair decision) is held
--      CONFLICT_AMBIGUOUS_OWNER before anything is classified, on every pass. One
--      exception: a person on the bootstrap placeholder, once a plain release says
--      the person gives the staged credential up. A RECONCILED row is not compared:
--      its live credential may change after READY.
--   1. System STAGED rows: a row with no directory reference takes the address
--      and the credential the staged row names (an operator repair may have set
--      them), unless the directory can not hold them, the address is reserved or
--      another row holds one of them; local/bootstrap rows reconcile without a
--      binding; an external credential is resolved ONLY through
--      `public.auth_directory_legacy_registrations` (r16 W2). When the
--      registration ID has no record row, the row is held (the live registry may
--      be read only to choose between CONFLICT_DISPUTED_NAMESPACE and
--      CONFLICT_UNMAPPED_NAMESPACE and their detail text; it never yields a
--      namespace).
--   2. Every STAGED credential named by another owner (another staged row of
--      either side, a row already disputed for it, any binding, or an unsettled
--      live person or Business link) is marked CONFLICT_DUPLICATE_CREDENTIAL, on
--      both rows, resolving legacy registration IDs through the legacy
--      registration record only (r16 W2). A Business link is compared by its
--      issuer and subject whatever its status, on a V1 schema and with Business
--      off too: it can only ever be bound under the OIDC namespace equal to its
--      own issuer. A person not settled names the staged (or accepted) credential,
--      held or not; settled and post-upgrade people are named by their bindings.
--      Any remaining STAGED row of either side whose effective pair (accepted,
--      else staged) is not its own witnessed pair and whose subject an unknown
--      witness reserves (`public.auth_directory_subject_reserved_by_unknown_witness`)
--      is marked CONFLICT_DUPLICATE_CREDENTIAL with detail
--      `subject reserved by a witness whose provider is not known` (r16 W3).
--      This runs before any statement below, or Business V3, gives a binding to
--      either side.
--   3. Business STAGED rows (Business V2 present): the link's V2 provider and
--      its namespace must be a VERIFIED OIDC issuer equal to the link's issuer.
--   4. Remaining System STAGED rows are bound and reconciled only with complete
--      legacy inventory, using the same rule as Business V3, with the staged subject
--      or the one an accepted repair decision names. A released Business
--      row whose link already has its binding (V3 ran) settles onto that binding;
--      no usable Business binding is ever inserted here. Last, still only with
--      complete inventory, every witnessed external credential of a settled row that
--      is keyed (by the legacy registration record for System, by verified OIDC
--      issuer for Business) and that no binding holds gets a REVOKED tombstone in
--      its owner's name (r14 N1, r16 W2), unless another owner who is not settled
--      yet names it (using the legacy registration record for System registrations):
--      then it waits for that decision.
--   5. Counts: V78's baseline counts and identity digest are never overwritten.
--      A missing or substituted staged row, a settled row whose binding is gone
--      or names another owner or credential, or a Business link with neither an
--      inventory row nor its enrollment attempt, holds (`legacy_inventory_missing`).
--      A witnessed credential that is keyed and still has no row holds as the last
--      reason (`witnessed_credential_unreserved`). Settled external person witnesses
--      whose registration ID has no row in `public.auth_directory_legacy_registrations`
--      are counted into `unresolved_witnesses` in the audit details on every pass
--      with complete inventory (r15 U1, r16 W2); they never hold and add nothing
--      to `outstanding_conflicts`.
--      Rows written after cutover are checked by both directions of mapping, not
--      counted.
--   6. CONFLICT_* rows are never moved by this script: only the audited repair
--      (docs/metadata-db.md §7.17) moves them, so a restart alone changes nothing.
--      Persist HELD with the reason, or READY (validating the two NOT VALID
--      CHECKs on public.users), with an append-only audit row either way.
-- =============================================================================

DO $reconcile$
DECLARE
    readiness             public.auth_directory_readiness%ROWTYPE;
    inventory             RECORD;
    rec                   RECORD;
    legacy_reg            RECORD;
    provider_rec          RECORD;
    ns_rec                RECORD;
    existing_binding      RECORD;
    chosen_binding_id     UUID;
    new_identity_id       UUID;
    person_identity_id    UUID;
    staged_email          TEXT;
    login_provider        TEXT;
    login_subject         TEXT;
    login_address         TEXT;
    login_is_placeholder  BOOLEAN;
    waiting_rows          BIGINT := 0;
    settled_rows          BIGINT := 0;
    waiting_is_final      BOOLEAN := FALSE;
    business_v2_present   BOOLEAN := FALSE;
    expected_sys          BIGINT;
    observed_sys          BIGINT := 0;
    unmatched_sys_users   BIGINT := 0;
    orphan_sys_identities BIGINT := 0;
    expected_biz          BIGINT;
    observed_biz          BIGINT := 0;
    unmatched_biz_links   BIGINT := 0;
    orphan_biz_bindings   BIGINT := 0;
    conflict_rows         BIGINT := 0;
    quarantined_rows      BIGINT := 0;
    disputed_bound        BIGINT := 0;
    witness_tombstones    BIGINT := 0;
    unreserved_witnesses  BIGINT := 0;
    unresolved_witnesses  BIGINT := 0;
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

    -- Read before the copy below: the copy's own rows are a trace of a committed pass.
    SELECT * INTO STRICT inventory FROM public.auth_directory_inventory_facts(readiness, FALSE);

    -- Record the verified provider namespaces standing at the cutover, once, before anything is classified (#1337 r16 W1,
    -- r17 X1). Only V78 writes `v78_staged` and the start-up guard keeps it; every pass that is not contradicted ends on
    -- another checkpoint. The copy needs positive proof of a first pass: `v78_staged` and no trace of a committed one.
    IF readiness.checkpoint = 'v78_staged' AND NOT inventory.cutover_contradicted THEN
        INSERT INTO public.auth_directory_legacy_registrations (
            registration_id, provider_id, provider_revision, namespace_kind, namespace_value, source, decision_audit_id
        )
        SELECT p.registration_id, p.id, ns.provider_revision, ns.namespace_kind, ns.namespace_value, 'cutover', NULL
          FROM public.auth_providers p
          JOIN public.auth_provider_namespaces ns
            ON ns.provider_id = p.id
           AND ns.provider_revision = p.revision
           AND ns.state = 'VERIFIED'
         WHERE p.registration_id NOT IN ('bootstrap', 'local')
        ON CONFLICT (registration_id) DO NOTHING;
    END IF;

    IF inventory.business_exists THEN
        SELECT EXISTS (
            SELECT 1 FROM information_schema.columns
             WHERE table_schema = 'business_auth' AND table_name = 'identity_links' AND column_name = 'provider_id'
        ) INTO business_v2_present;

        live_links := $q$
            UNION ALL
            SELECT 'oidc_issuer', l.issuer, l.subject, 'business', l.principal_id
              FROM business_auth.identity_links l
        $q$;
    END IF;

    -- -----------------------------------------------------------------------
    -- 0. A released row (and an operator record row) must carry its accepted repair decision; a contradicted first pass
    --    classifies nothing
    -- -----------------------------------------------------------------------
    IF inventory.unaudited_repairs = 0 AND NOT inventory.cutover_contradicted THEN
        -- The decision removed the source: nothing is left to own a key, and the staged row stays as the record.
        UPDATE public.auth_directory_inventory inv
           SET disposition = 'RECONCILED', conflict_detail = 'source_removed', updated_at = NOW()
         WHERE inv.inventory_generation = readiness.inventory_generation
           AND inv.disposition = 'STAGED'
           AND inv.revision > 1
           AND inv.decision_outcome = 'source_removed'
           AND (inv.source_kind = 'system_user' OR inv.source_id = ANY (inventory.gone_links));

        -- A person's staged credential is the checkpoint's observation too (r13 M2). A person whose own row now names another
        -- one than was staged, or than an accepted repair decision names, is held with both observations readable. A person
        -- without a directory reference is not compared: the staged row is what names their login. The bootstrap placeholder
        -- names nobody's credential, so a plain release on record (block F, revision above one) settles it without a binding.
        UPDATE public.auth_directory_inventory inv
           SET disposition = 'CONFLICT_AMBIGUOUS_OWNER',
               conflict_detail = 'person credential differs from the staged credential', updated_at = NOW()
          FROM public.users u
         WHERE inv.inventory_generation = readiness.inventory_generation
           AND inv.source_kind = 'system_user'
           AND inv.disposition = 'STAGED'
           AND u.id = inv.source_id
           AND u.kind = 'human'
           AND u.auth_identity_id IS NOT NULL
           AND (COALESCE(inv.decision_accepted_issuer, inv.raw_issuer),
                COALESCE(inv.decision_accepted_subject, inv.raw_subject)) IS DISTINCT FROM (u.provider, u.provider_subject)
           AND NOT (
               u.provider = 'bootstrap'
               AND public.auth_directory_placeholder_login(u.provider, u.provider_subject, u.email)
               AND inv.revision > 1
               AND inv.decision_outcome IS NOT DISTINCT FROM 'released'
               AND inv.decision_accepted_subject IS NULL
           );

        IF inventory.business_exists THEN
            -- The staged issuer and subject are the checkpoint's observation and are never rewritten from the link (r11 D4).
            -- A link that now names another credential than was staged, or than an accepted repair decision names, is held;
            -- both observations stay readable, the staged columns and the link row. An exact restore keeps its path.
            EXECUTE $links$
                UPDATE public.auth_directory_inventory inv
                   SET disposition = 'CONFLICT_AMBIGUOUS_OWNER',
                       conflict_detail = 'link credential differs from the staged credential', updated_at = NOW()
                  FROM business_auth.identity_links l
                 WHERE inv.inventory_generation = $1
                   AND inv.source_kind = 'business_identity_link'
                   AND inv.disposition = 'STAGED'
                   AND l.id = inv.source_id
                   AND (COALESCE(inv.decision_accepted_issuer, inv.raw_issuer),
                        COALESCE(inv.decision_accepted_subject, inv.raw_subject)) IS DISTINCT FROM (l.issuer, l.subject)
            $links$ USING readiness.inventory_generation;
        END IF;

        -- -------------------------------------------------------------------
        -- 1. System STAGED rows: address, then credential namespace
        -- -------------------------------------------------------------------
        LOOP
            waiting_rows := 0;
            settled_rows := 0;
            FOR rec IN
                SELECT inv.source_id, inv.normalized_email AS staged_email,
                       COALESCE(inv.decision_accepted_issuer, inv.raw_issuer) AS staged_provider,
                       COALESCE(inv.decision_accepted_subject, inv.raw_subject) AS staged_subject,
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
                -- repaired login. Every other person's own row names it: step 0 left only a row that agrees with the staged
                -- or accepted credential, or the placeholder a release settles.
                login_provider := rec.provider;
                login_subject := rec.provider_subject;
                login_address := rec.email;
                IF person_identity_id IS NULL THEN
                    login_provider := rec.staged_provider;
                    login_subject := rec.staged_subject;
                    -- The address this row is given below: the staged (or block A's repaired) key.
                    login_address := rec.staged_email;
                END IF;
                -- A placeholder is decided by its subject too, never by the name alone (V78 section 6b, r17 X3). The address is
                -- the row's own: as the old binary stored it (a disputed person's row is left as it was), or the key it is given.
                login_is_placeholder := public.auth_directory_placeholder_login(login_provider, login_subject, rec.email)
                                        OR public.auth_directory_placeholder_login(login_provider, login_subject, login_address);

                IF login_provider IS NULL OR login_subject IS NULL
                   OR (NOT login_is_placeholder
                       AND NOT (btrim(login_subject) <> '' AND char_length(login_subject) <= 512)) THEN
                    -- Same predicate as chk_auth_identity_bindings_subject.
                    UPDATE public.auth_directory_inventory
                       SET disposition = 'CONFLICT_UNREPRESENTABLE_CREDENTIAL',
                           conflict_detail = 'subject the directory can not hold', updated_at = NOW()
                     WHERE inventory_generation = readiness.inventory_generation
                       AND source_kind = 'system_user' AND source_id = rec.source_id;
                    CONTINUE;
                END IF;

                IF person_identity_id IS NULL THEN
                    -- The key LoginEmailNormalizer gives, whatever the collation (r11 D8, r14 N4): a value whose live key is
                    -- ASCII is keyed by auth_legacy_login_email_key; a repaired non-ASCII key is the operator's, as proved, and
                    -- the format check below refuses it unless it is already lower case; a person with no key stays held.
                    staged_email := CASE
                        WHEN rec.staged_email IS NOT NULL
                            THEN COALESCE(public.auth_legacy_login_email_key(rec.staged_email), rec.staged_email)
                        ELSE public.auth_legacy_login_email_key(rec.email)
                    END;
                    IF staged_email IS NULL THEN
                        UPDATE public.auth_directory_inventory
                           SET disposition = 'CONFLICT_UNREPRESENTABLE_EMAIL', conflict_detail = 'non-ASCII address held for repair',
                               updated_at = NOW()
                         WHERE inventory_generation = readiness.inventory_generation
                           AND source_kind = 'system_user' AND source_id = rec.source_id;
                        CONTINUE;
                    END IF;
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
                    -- A non-ASCII key can only be compared with proved keys: while another person's non-ASCII address has
                    -- none, the two may be one login, so neither gets a directory row (r14 N4). An ASCII key does not wait.
                    IF public.auth_legacy_login_email_key(staged_email) IS NULL AND EXISTS (
                        SELECT 1
                          FROM public.users o
                          LEFT JOIN public.auth_directory_inventory oi
                            ON oi.inventory_generation = readiness.inventory_generation
                           AND oi.source_kind = 'system_user'
                           AND oi.source_id = o.id
                         WHERE o.kind = 'human'
                           AND o.id <> rec.user_id
                           AND o.auth_identity_id IS NULL
                           AND oi.normalized_email IS NULL
                           AND public.auth_legacy_login_email_key(o.email) IS NULL
                    ) THEN
                        UPDATE public.auth_directory_inventory
                           SET disposition = 'CONFLICT_UNREPRESENTABLE_EMAIL',
                               conflict_detail = 'another non-ASCII address is still unproved', updated_at = NOW()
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
                                      WHEN o.auth_identity_id IS NULL
                                          THEN COALESCE(oi.normalized_email, public.auth_legacy_login_email_key(o.email))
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

                IF login_is_placeholder THEN
                    -- No binding goes with this login. One the row recorded before it was released stays in the directory for
                    -- its owner, but is no longer what this row settled on.
                    UPDATE public.auth_directory_inventory
                       SET identity_id = person_identity_id, binding_id = NULL, disposition = 'RECONCILED',
                           conflict_detail = NULL, updated_at = NOW()
                     WHERE inventory_generation = readiness.inventory_generation
                       AND source_kind = 'system_user' AND source_id = rec.source_id;
                    CONTINUE;
                END IF;

                SELECT lr.provider_id, lr.provider_revision, lr.namespace_kind, lr.namespace_value
                  INTO legacy_reg
                  FROM public.auth_directory_legacy_registrations lr
                 WHERE lr.registration_id = login_provider;
                IF NOT FOUND THEN
                    -- Label-only read of the live registry: never yields a namespace, only chooses between
                    -- CONFLICT_DISPUTED_NAMESPACE and CONFLICT_UNMAPPED_NAMESPACE and sets conflict_detail (r16 W2 R2).
                    SELECT p.id, p.revision INTO provider_rec
                      FROM public.auth_providers p
                     WHERE p.registration_id = login_provider;
                    IF NOT FOUND THEN
                        UPDATE public.auth_directory_inventory
                           SET identity_id = person_identity_id,
                               disposition = 'CONFLICT_UNMAPPED_NAMESPACE', conflict_detail = 'no provider for registration_id',
                               updated_at = NOW()
                         WHERE inventory_generation = readiness.inventory_generation
                           AND source_kind = 'system_user' AND source_id = rec.source_id;
                    ELSE
                        SELECT ns.state
                          INTO ns_rec
                          FROM public.auth_provider_namespaces ns
                         WHERE ns.provider_id = provider_rec.id AND ns.provider_revision = provider_rec.revision;
                        UPDATE public.auth_directory_inventory
                           SET identity_id = person_identity_id,
                               provider_id = provider_rec.id, provider_revision = provider_rec.revision,
                               disposition = CASE
                                   WHEN FOUND AND ns_rec.state = 'DISPUTED' THEN 'CONFLICT_DISPUTED_NAMESPACE'
                                   ELSE 'CONFLICT_UNMAPPED_NAMESPACE'
                               END,
                               conflict_detail = CASE
                                   WHEN FOUND AND ns_rec.state = 'VERIFIED' THEN 'registration not in legacy registration record'
                                   ELSE 'provider namespace not verified'
                               END,
                               updated_at = NOW()
                         WHERE inventory_generation = readiness.inventory_generation
                           AND source_kind = 'system_user' AND source_id = rec.source_id;
                    END IF;
                    CONTINUE;
                END IF;

                UPDATE public.auth_directory_inventory
                   SET identity_id = person_identity_id,
                       provider_id = legacy_reg.provider_id, provider_revision = legacy_reg.provider_revision,
                       namespace_kind = legacy_reg.namespace_kind, namespace_value = legacy_reg.namespace_value,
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
                -- Both sides name the staged pair, or the pair an accepted repair decision admitted instead (r11 D4, r13 M2).
                -- A Business link can only be bound under the OIDC namespace equal to its issuer, so its own columns are its key.
                -- A person's stored namespace may come from an earlier pass that judged another registration: it is a key only
                -- when the legacy registration record maps the registration that goes with the subject to that namespace (r16 W2 R3).
                SELECT inv.source_kind, inv.source_id, inv.side, inv.owner_id, inv.disposition, inv.normalized_email, pair.issuer,
                       CASE
                           WHEN inv.side = 'business' THEN 'oidc_issuer'
                           WHEN EXISTS (
                               SELECT 1
                                 FROM public.auth_directory_legacy_registrations lr
                                WHERE lr.registration_id = pair.issuer
                                  AND lr.namespace_kind = inv.namespace_kind
                                  AND lr.namespace_value = inv.namespace_value
                           ) THEN inv.namespace_kind
                       END AS namespace_kind,
                       CASE inv.side WHEN 'business' THEN pair.issuer ELSE inv.namespace_value END AS namespace_value,
                       pair.subject
                  FROM public.auth_directory_inventory inv
                 CROSS JOIN LATERAL (
                     SELECT COALESCE(inv.decision_accepted_issuer, inv.raw_issuer) AS issuer,
                            COALESCE(inv.decision_accepted_subject, inv.raw_subject) AS subject
                 ) pair
                 WHERE inv.inventory_generation = $1
                   AND inv.disposition <> 'RECONCILED'
            ),
            named (namespace_kind, namespace_value, subject, side, owner_id) AS (
                SELECT st.namespace_kind, st.namespace_value, st.subject, st.side, st.owner_id
                  FROM staged st
                 WHERE st.namespace_kind IS NOT NULL
                UNION ALL
                -- A person not settled names the credential through the legacy registration record too, whatever an earlier pass
                -- stored: held for a contradiction (r13 M2), disputed for the address, or gone (r16 W2 R3).
                SELECT lr.namespace_kind, lr.namespace_value, st.subject, st.side, st.owner_id
                  FROM staged st
                  JOIN public.auth_directory_legacy_registrations lr ON lr.registration_id = st.issuer
                 WHERE st.side = 'system'
                   AND NOT public.auth_directory_placeholder_login(st.issuer, st.subject, st.normalized_email)
                UNION ALL
                SELECT b.namespace_kind, b.namespace_value, b.subject, b.side, b.local_account_id
                  FROM public.auth_identity_bindings b
                UNION ALL
                -- Live public.users rows only for people who are neither settled nor post-upgrade bound: a settled person
                -- and a person created after the upgrade are named by their bindings (and local/bootstrap never match lr),
                -- while an unsettled person or one whose staged row went missing still disputes the credential.
                SELECT lr.namespace_kind, lr.namespace_value, u.provider_subject, 'system', u.id
                  FROM public.users u
                  JOIN public.auth_directory_legacy_registrations lr ON lr.registration_id = u.provider
                 WHERE u.kind = 'human'
                   AND NOT public.auth_directory_placeholder_login(u.provider, u.provider_subject, u.email)
                   AND NOT EXISTS (
                       SELECT 1
                         FROM public.auth_directory_inventory uinv
                        WHERE uinv.inventory_generation = $1
                          AND uinv.source_kind = 'system_user'
                          AND uinv.source_id = u.id
                          AND uinv.disposition IN ('RECONCILED', 'QUARANTINED_NO_EMAIL')
                   )
                   AND NOT EXISTS (
                       SELECT 1
                         FROM public.auth_identity_bindings ub
                        WHERE ub.side = 'system'
                          AND ub.local_account_id = u.id
                   )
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

        -- A STAGED row of either side whose effective pair (accepted, else staged) is not its own witnessed pair cannot bind
        -- a subject reserved by an unknown witness (#1337 r16 W3 / C2T-1). A row binding its own witnessed pair is spared.
        UPDATE public.auth_directory_inventory inv
           SET disposition = 'CONFLICT_DUPLICATE_CREDENTIAL',
               conflict_detail = 'subject reserved by a witness whose provider is not known',
               updated_at = NOW()
         WHERE inv.inventory_generation = readiness.inventory_generation
           AND inv.disposition = 'STAGED'
           AND (
               inv.side = 'business'
               OR NOT public.auth_directory_placeholder_login(
                   COALESCE(inv.decision_accepted_issuer, inv.raw_issuer),
                   COALESCE(inv.decision_accepted_subject, inv.raw_subject),
                   inv.normalized_email
               )
           )
           AND (COALESCE(inv.decision_accepted_issuer, inv.raw_issuer),
                COALESCE(inv.decision_accepted_subject, inv.raw_subject))
               IS DISTINCT FROM (inv.witnessed_issuer, inv.witnessed_subject)
           AND public.auth_directory_subject_reserved_by_unknown_witness(
               COALESCE(inv.decision_accepted_subject, inv.raw_subject)
           );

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
                       updated_at = NOW()
                 WHERE inventory_generation = readiness.inventory_generation
                   AND source_kind = 'business_identity_link' AND source_id = rec.source_id;
            END LOOP;
        END IF;

        -- -------------------------------------------------------------------
        -- 4. Bind the remaining System STAGED rows only with complete legacy inventory
        -- -------------------------------------------------------------------
        FOR rec IN
            SELECT inv.source_id, inv.identity_id, inv.provider_id, inv.provider_revision, inv.namespace_kind,
                   inv.namespace_value, COALESCE(inv.decision_accepted_subject, inv.raw_subject) AS subject, u.is_active
              FROM public.auth_directory_inventory inv
              JOIN public.users u ON u.id = inv.source_id
             WHERE inv.inventory_generation = readiness.inventory_generation
               AND inv.source_kind = 'system_user'
               AND inv.disposition = 'STAGED'
               AND inv.namespace_kind IS NOT NULL
               AND inventory.is_complete
             ORDER BY inv.source_id
        LOOP
            SELECT b.id, b.side, b.local_account_id
              INTO existing_binding
              FROM public.auth_identity_bindings b
             WHERE b.namespace_kind = rec.namespace_kind
               AND b.namespace_value = rec.namespace_value
               AND b.subject = rec.subject;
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
                    rec.provider_id, rec.provider_revision, rec.namespace_kind, rec.namespace_value, rec.subject,
                    CASE WHEN rec.is_active THEN 'ACTIVE' ELSE 'DISABLED' END,
                    TRUE, nextval('public.auth_directory_generation_seq'), 1
                );
            END IF;
            UPDATE public.auth_directory_inventory
               SET binding_id = chosen_binding_id, disposition = 'RECONCILED', conflict_detail = NULL, updated_at = NOW()
             WHERE inventory_generation = readiness.inventory_generation
               AND source_kind = 'system_user' AND source_id = rec.source_id;
        END LOOP;

        -- A Business row released after V3: its link already has the binding, and the link's composite foreign key
        -- proves owner and credential. Nothing is inserted (r7 H4).
        IF inventory.business_v3_present AND inventory.is_complete THEN
            EXECUTE $links$
                UPDATE public.auth_directory_inventory inv
                   SET binding_id = l.auth_binding_id, namespace_kind = l.namespace_kind, namespace_value = l.issuer,
                       disposition = 'QUARANTINED_NO_EMAIL', conflict_detail = NULL, updated_at = NOW()
                  FROM business_auth.identity_links l
                 WHERE inv.inventory_generation = $1
                   AND inv.source_kind = 'business_identity_link'
                   AND inv.disposition = 'STAGED'
                   AND l.id = inv.source_id
                   AND l.auth_binding_id IS NOT NULL
            $links$ USING readiness.inventory_generation;
        END IF;

        -- A credential the upgrade witnessed is never freed by a repair (r14 N1). A settled row may have given it up (blocks B,
        -- C, F and G): when no binding holds its key, a tombstone in the row's own name does, for good. It waits while another
        -- owner who is not settled names the key, by the witnessed, staged, accepted or live pair, or through a registration
        -- whose namespace is not known yet: Business V3 stops on a key somebody else owns, and the award is the operator's.
        IF inventory.is_complete THEN
            EXECUTE $tombstone$
                WITH live (namespace_kind, namespace_value, subject, side, owner_id) AS (
                    SELECT NULL::TEXT, NULL::TEXT, NULL::TEXT, NULL::TEXT, NULL::UUID WHERE FALSE
            $tombstone$ || live_links || $tombstone$
                ),
                undecided AS (
                    SELECT inv.side, inv.owner_id, pair.issuer, pair.subject
                      FROM public.auth_directory_inventory inv
                      LEFT JOIN public.users u ON inv.side = 'system' AND u.id = inv.source_id
                     CROSS JOIN LATERAL (
                         VALUES (inv.witnessed_issuer, inv.witnessed_subject),
                                (inv.raw_issuer, inv.raw_subject),
                                (inv.decision_accepted_issuer, inv.decision_accepted_subject),
                                (u.provider, u.provider_subject)
                     ) AS pair (issuer, subject)
                     WHERE inv.inventory_generation = $1
                       AND inv.disposition NOT IN ('RECONCILED', 'QUARANTINED_NO_EMAIL')
                       AND (
                           inv.side = 'business'
                           OR NOT public.auth_directory_placeholder_login(pair.issuer, pair.subject, inv.normalized_email)
                       )
                )
                INSERT INTO public.auth_identity_bindings (
                    id, identity_id, side, local_account_id,
                    provider_id, provider_revision, namespace_kind, namespace_value, subject,
                    state, ever_active, generation, revision, revoked_at
                )
                SELECT gen_random_uuid(), w.identity_id, w.side, w.owner_id,
                       w.provider_id, w.provider_revision, w.namespace_kind, w.namespace_value, w.subject,
                       'REVOKED', TRUE, nextval('public.auth_directory_generation_seq'), 1, NOW()
                  FROM (
                      SELECT DISTINCT ON (c.namespace_kind, c.namespace_value, c.subject) c.*, u.auth_identity_id AS identity_id
                        FROM public.auth_directory_witnessed_credentials($1) c
                        LEFT JOIN public.users u ON c.side = 'system' AND u.id = c.source_id
                       WHERE c.settled
                       ORDER BY c.namespace_kind, c.namespace_value, c.subject, c.source_kind, c.source_id
                  ) w
                 WHERE NOT EXISTS (
                           SELECT 1 FROM public.auth_identity_bindings b
                            WHERE b.namespace_kind = w.namespace_kind
                              AND b.namespace_value = w.namespace_value
                              AND b.subject = w.subject
                       )
                   AND NOT EXISTS (
                           SELECT 1 FROM live l
                            WHERE l.namespace_kind = w.namespace_kind
                              AND l.namespace_value = w.namespace_value
                              AND l.subject = w.subject
                              AND (l.side <> w.side OR l.owner_id <> w.owner_id)
                       )
                   AND NOT EXISTS (
                           SELECT 1 FROM undecided o
                            WHERE o.subject = w.subject
                              AND (o.side <> w.side OR o.owner_id <> w.owner_id)
                              AND CASE o.side
                                      WHEN 'business' THEN w.namespace_kind = 'oidc_issuer' AND o.issuer = w.namespace_value
                                      ELSE NOT EXISTS (
                                          SELECT 1
                                            FROM public.auth_directory_legacy_registrations lr
                                           WHERE lr.registration_id = o.issuer
                                             AND (lr.namespace_kind, lr.namespace_value)
                                                 IS DISTINCT FROM (w.namespace_kind, w.namespace_value)
                                      )
                                  END
                       )
            $tombstone$ USING readiness.inventory_generation;
            GET DIAGNOSTICS witness_tombstones = ROW_COUNT;

            SELECT COUNT(*)
              INTO unreserved_witnesses
              FROM public.auth_directory_witnessed_credentials(readiness.inventory_generation) w
             WHERE w.settled
               AND NOT EXISTS (
                   SELECT 1 FROM public.auth_identity_bindings b
                    WHERE b.namespace_kind = w.namespace_kind
                      AND b.namespace_value = w.namespace_value
                      AND b.subject = w.subject
               );

            SELECT COUNT(*)
              INTO unresolved_witnesses
              FROM public.auth_directory_inventory inv
             WHERE inv.inventory_generation = readiness.inventory_generation
               AND inv.side = 'system'
               AND inv.disposition IN ('RECONCILED', 'QUARANTINED_NO_EMAIL')
               AND inv.decision_outcome IS DISTINCT FROM 'source_removed'
               AND NOT public.auth_directory_placeholder_login(inv.witnessed_issuer, inv.witnessed_subject, inv.normalized_email)
               -- Same predicate as chk_auth_identity_bindings_subject.
               AND btrim(inv.witnessed_subject) <> ''
               AND char_length(inv.witnessed_subject) <= 512
               AND NOT EXISTS (
                   SELECT 1
                     FROM public.auth_directory_legacy_registrations lr
                    WHERE lr.registration_id = inv.witnessed_issuer
               );
        END IF;
    END IF;

    -- -----------------------------------------------------------------------
    -- 5. Counts against the baseline, and both directions of mapping
    -- -----------------------------------------------------------------------
    SELECT COUNT(*) FILTER (WHERE disposition = 'RECONCILED')
      INTO observed_sys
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

    IF inventory.business_exists THEN
        SELECT COUNT(*) FILTER (WHERE disposition IN ('RECONCILED', 'QUARANTINED_NO_EMAIL'))
          INTO observed_biz
          FROM public.auth_directory_inventory
         WHERE inventory_generation = readiness.inventory_generation
           AND source_kind = 'business_identity_link';

        IF inventory.business_v3_present THEN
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

            -- A tombstone of a credential a Business row witnessed has no link and is no orphan (r14 N1).
            EXECUTE $q$
                SELECT COUNT(*)
                  FROM public.auth_identity_bindings b
                 WHERE b.side = 'business'
                   AND NOT EXISTS (SELECT 1 FROM business_auth.identity_links l WHERE l.auth_binding_id = b.id)
                   AND NOT (
                       b.state = 'REVOKED'
                       AND b.namespace_kind = 'oidc_issuer'
                       AND EXISTS (
                           SELECT 1 FROM public.auth_directory_inventory inv
                            WHERE inv.inventory_generation = $1
                              AND inv.source_kind = 'business_identity_link'
                              AND inv.owner_id = b.local_account_id
                              AND inv.witnessed_issuer = b.namespace_value
                              AND inv.witnessed_subject = b.subject
                              AND inv.decision_outcome IS DISTINCT FROM 'source_removed'
                       )
                   )
            $q$ INTO orphan_biz_bindings USING readiness.inventory_generation;
        END IF;
    END IF;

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
            WHEN inventory.cutover_contradicted THEN 'cutover_state_contradicted'
            WHEN inventory.inventory_lost THEN 'missing_prior_business_inventory'
            WHEN inventory.unaudited_repairs > 0 THEN 'repair_unaudited'
            WHEN inventory.missing_sources > 0 THEN 'legacy_source_missing'
            WHEN conflict_rows > 0 THEN 'inventory_conflicts_outstanding'
            WHEN NOT inventory.is_complete THEN 'legacy_inventory_missing'
            WHEN inventory.business_exists AND NOT inventory.business_v3_present THEN 'business_schema_unreconciled'
            WHEN disputed_bound > 0 THEN 'disputed_provider_namespace'
            WHEN unmatched_sys_users > 0 OR orphan_sys_identities > 0 OR observed_sys <> expected_sys
                THEN 'system_inventory_count_mismatch'
            WHEN unmatched_biz_links > 0 OR orphan_biz_bindings > 0 THEN 'business_bindings_unmatched'
            WHEN observed_biz <> expected_biz THEN 'business_inventory_count_mismatch'
            WHEN unreserved_witnesses > 0 THEN 'witnessed_credential_unreserved'
            ELSE NULL
        END;

    -- -----------------------------------------------------------------------
    -- 6. Commit HELD or READY and record append-only audit row
    -- -----------------------------------------------------------------------
    IF next_hold_reason IS NOT NULL THEN
        -- A contradicted first pass does not move the checkpoint: every restart finds the same contradiction (r17 X1).
        UPDATE public.auth_directory_readiness
           SET phase = 'HELD',
               checkpoint = CASE WHEN inventory.cutover_contradicted THEN checkpoint ELSE 'reconciliation_held' END,
               observed_system_count = observed_sys,
               observed_business_count = observed_biz,
               outstanding_conflicts = inventory.unaudited_repairs + inventory.missing_sources + inventory.missing_bindings
                                       + conflict_rows + disputed_bound + unmatched_sys_users
                                       + orphan_sys_identities + inventory.unaccounted_biz_links + unmatched_biz_links
                                       + orphan_biz_bindings + unreserved_witnesses
                                       + CASE WHEN inventory.cutover_contradicted THEN 1 ELSE 0 END,
               quarantined_count = quarantined_rows,
               business_schema_detected = (inventory.business_exists OR inventory.inventory_lost OR readiness.business_schema_detected),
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
               business_schema_detected = (inventory.business_exists OR inventory.inventory_lost OR readiness.business_schema_detected),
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
            'present_system', inventory.present_sys,
            'observed_system', observed_sys,
            'expected_business', expected_biz,
            'present_business', inventory.present_biz,
            'observed_business', observed_biz,
            'conflicts', conflict_rows,
            'missing_sources', inventory.missing_sources,
            'missing_bindings', inventory.missing_bindings,
            'business_inventory_lost', inventory.inventory_lost,
            'cutover_contradicted', inventory.cutover_contradicted,
            'unaccounted_business_links', inventory.unaccounted_biz_links,
            'witness_tombstones', witness_tombstones,
            'unreserved_witnesses', unreserved_witnesses,
            'unresolved_witnesses', unresolved_witnesses,
            'quarantined', quarantined_rows
        )
    );
END
$reconcile$;
