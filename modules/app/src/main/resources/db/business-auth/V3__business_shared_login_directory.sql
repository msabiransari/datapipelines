-- =============================================================================
-- business_auth V3 — Shared login directory binding references, non-authenticating
-- target intents, and verified enrollment attempt staging (#1337, implementation §2.2)
--
-- Applied ONLY when datapipelines.business.enabled=true, by the verified
-- migration login, after public V78 and Business V2.
--
-- Invariants:
--   1. Every bound link in `business_auth.identity_links` carries a non-defaulted
--      `auth_binding_id` referencing `public.auth_identity_bindings` via a
--      composite FK verifying `(id, 'business', principal_id, 'oidc_issuer', issuer, subject)`.
--   2. Direct pre-migration inserts into `business_auth.identity_links` fail at
--      PostgreSQL NOT NULL / CHECK / FK constraints without triggers.
--   3. Legacy V1/V2 links are backfilled against V2's `provider_id` and
--      `public.auth_provider_namespaces` before the constraints are added;
--      unambiguous email-less legacy links are bound and individually QUARANTINED.
--      A link whose staged row the reconciliation pass before V3 disputed, or
--      that has no staged row, stops V3; the committed dispositions stay.
--   4. Raw target-only intents (`CreatePendingIdentityLink`) live outside bound
--      links in `business_auth.identity_link_intents` and cannot occupy a shared
--      credential or authenticate.
-- =============================================================================

DO $check$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${runtimeRole}') THEN
        RAISE EXCEPTION 'the runtime login does not exist: run the role provisioning step first';
    END IF;
    IF '${runtimeRole}' = current_user THEN
        RAISE EXCEPTION 'the runtime login and the migration login are the same login';
    END IF;
END
$check$;

-- ---------------------------------------------------------------------------
-- 1. Non-authenticating target intents (raw CreatePendingIdentityLink rows)
-- ---------------------------------------------------------------------------

CREATE TABLE business_auth.identity_link_intents (
    id              UUID        NOT NULL,
    principal_id    UUID        NOT NULL,
    principal_kind  TEXT        NOT NULL DEFAULT 'human',
    issuer          TEXT        NOT NULL,
    subject         TEXT        NOT NULL,
    status          TEXT        NOT NULL DEFAULT 'PENDING',
    revision        BIGINT      NOT NULL DEFAULT 1,
    source_revision BIGINT      NOT NULL DEFAULT 1,
    revoked_at      TIMESTAMPTZ NULL,
    revoked_reason  TEXT        NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_business_identity_link_intents PRIMARY KEY (id),
    CONSTRAINT fk_business_identity_link_intents_human FOREIGN KEY (principal_id, principal_kind)
        REFERENCES business_auth.principals (id, kind) ON DELETE RESTRICT,
    CONSTRAINT chk_business_identity_link_intents_pkind CHECK (principal_kind = 'human'),
    CONSTRAINT chk_business_identity_link_intents_issuer CHECK (btrim(issuer) <> '' AND char_length(issuer) <= 512),
    CONSTRAINT chk_business_identity_link_intents_subject CHECK (btrim(subject) <> '' AND char_length(subject) <= 512),
    CONSTRAINT chk_business_identity_link_intents_status CHECK (status IN ('PENDING', 'REVOKED', 'CONVERTED')),
    CONSTRAINT chk_business_identity_link_intents_rev CHECK (revision >= 1 AND source_revision >= 1),
    CONSTRAINT chk_business_identity_link_intents_revoked CHECK (
        (status = 'REVOKED' AND revoked_at IS NOT NULL)
        OR (status <> 'REVOKED' AND revoked_at IS NULL)
    )
);

CREATE INDEX idx_business_identity_link_intents_principal
    ON business_auth.identity_link_intents (principal_id, status);

-- ---------------------------------------------------------------------------
-- 2. Verified enrollment attempts (#1254 reservePending / confirmPending / abortPending)
-- ---------------------------------------------------------------------------

CREATE TABLE business_auth.identity_link_attempts (
    attempt_id        UUID        NOT NULL,
    link_id           UUID        NOT NULL,
    principal_id      UUID        NOT NULL,
    principal_kind    TEXT        NOT NULL DEFAULT 'human',
    provider_id       UUID        NOT NULL,
    provider_revision BIGINT      NOT NULL,
    auth_identity_id  UUID        NOT NULL,
    auth_binding_id   UUID        NOT NULL,
    generation        BIGINT      NOT NULL,
    state             TEXT        NOT NULL,
    domain_receipt_id TEXT        NULL,
    expected_pins_json JSONB      NOT NULL DEFAULT '{}'::jsonb,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_business_identity_link_attempts PRIMARY KEY (attempt_id),
    CONSTRAINT fk_business_identity_link_attempts_human FOREIGN KEY (principal_id, principal_kind)
        REFERENCES business_auth.principals (id, kind) ON DELETE RESTRICT,
    CONSTRAINT fk_business_identity_link_attempts_provider FOREIGN KEY (provider_id)
        REFERENCES public.auth_providers (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_identity_link_attempts_pkind CHECK (principal_kind = 'human'),
    CONSTRAINT chk_business_identity_link_attempts_state CHECK (
        state IN ('PENDING', 'CONFIRMED', 'ACTIVATED', 'ABORTED')
    ),
    CONSTRAINT chk_business_identity_link_attempts_rev CHECK (provider_revision >= 1 AND generation >= 1),
    CONSTRAINT chk_business_identity_link_attempts_receipt CHECK (
        (state IN ('CONFIRMED', 'ACTIVATED') AND domain_receipt_id IS NOT NULL AND btrim(domain_receipt_id) <> ''
            AND char_length(domain_receipt_id) <= 256)
        OR (state IN ('PENDING', 'ABORTED') AND domain_receipt_id IS NULL)
    ),
    CONSTRAINT chk_business_identity_link_attempts_pins CHECK (jsonb_typeof(expected_pins_json) = 'object')
);

-- One attempt at a time holds a link ID; an aborted one stays as history and leaves the ID to a fresh attempt.
CREATE UNIQUE INDEX uq_business_identity_link_attempts_link
    ON business_auth.identity_link_attempts (link_id)
    WHERE state <> 'ABORTED';

CREATE INDEX idx_business_identity_link_attempts_principal
    ON business_auth.identity_link_attempts (principal_id, state);

-- ---------------------------------------------------------------------------
-- 3. Extend business_auth.identity_links and backfill shared bindings idempotently
-- ---------------------------------------------------------------------------

ALTER TABLE business_auth.identity_links
    ADD COLUMN auth_binding_id   UUID NULL,
    ADD COLUMN auth_binding_side TEXT NULL,
    ADD COLUMN namespace_kind    TEXT NULL;

DO $backfill$
DECLARE
    readiness          public.auth_directory_readiness%ROWTYPE;
    link_rec           RECORD;
    ns_rec             RECORD;
    existing_binding   RECORD;
    chosen_binding_id  UUID;
    target_state       TEXT;
    target_ever_active BOOLEAN;
    unmapped_count     INTEGER := 0;
    conflict_count     INTEGER := 0;
    missing_count      INTEGER := 0;
BEGIN
    SELECT *
      INTO readiness
      FROM public.auth_directory_readiness
     WHERE singleton_key = 1
       FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'business_auth V3 backfill stopped: public.auth_directory_readiness row is missing';
    END IF;

    -- Evaluate the same inventory rule as the System binder under the readiness lock.
    IF (SELECT is_complete FROM public.auth_directory_inventory_facts(readiness, TRUE)) IS NOT TRUE THEN
        RAISE EXCEPTION 'business_auth V3 backfill stopped: incomplete legacy inventory; public readiness remains HELD';
    END IF;

    -- Bind each legacy link against its V2 provider and verified namespace revision (#1337 A.1, r3 D1). A link binds only
    -- when its staged inventory row is still STAGED: the committed reconciliation pass before V3 marked every disputed row
    -- (a credential another owner names, an unmapped namespace) and no pass re-creates a missing staged row.
    FOR link_rec IN
        SELECT l.id, l.principal_id, l.provider_id, l.issuer, l.subject, l.status, l.revoked_at,
               p.revision AS provider_revision,
               inv.disposition,
               inv.witnessed_issuer,
               inv.witnessed_subject
          FROM business_auth.identity_links l
          LEFT JOIN public.auth_providers p ON p.id = l.provider_id
          LEFT JOIN public.auth_directory_inventory inv
            ON inv.inventory_generation = readiness.inventory_generation
           AND inv.source_kind = 'business_identity_link'
           AND inv.source_id = l.id
         ORDER BY l.created_at ASC, l.id ASC
    LOOP
        IF link_rec.disposition IS NULL THEN
            missing_count := missing_count + 1;
            CONTINUE;
        END IF;
        IF link_rec.disposition <> 'STAGED' THEN
            conflict_count := conflict_count + 1;
            CONTINUE;
        END IF;

        SELECT ns.namespace_kind, ns.namespace_value, ns.state, ns.provider_revision
          INTO ns_rec
          FROM public.auth_provider_namespaces ns
         WHERE ns.provider_id = link_rec.provider_id
           AND ns.provider_revision = link_rec.provider_revision;

        IF NOT FOUND OR ns_rec.state <> 'VERIFIED' OR ns_rec.namespace_kind <> 'oidc_issuer'
           OR ns_rec.namespace_value <> link_rec.issuer THEN
            unmapped_count := unmapped_count + 1;
            CONTINUE;
        END IF;

        -- #1337 r16 W3 (C2T-1): a link whose effective pair is not its own witnessed pair cannot bind a subject
        -- reserved by an unknown witness.
        IF (link_rec.issuer, link_rec.subject) IS DISTINCT FROM (link_rec.witnessed_issuer, link_rec.witnessed_subject)
           AND public.auth_directory_subject_reserved_by_unknown_witness(link_rec.subject) THEN
            conflict_count := conflict_count + 1;
            CONTINUE;
        END IF;

        SELECT b.id, b.side, b.local_account_id
          INTO existing_binding
          FROM public.auth_identity_bindings b
         WHERE b.namespace_kind = ns_rec.namespace_kind
           AND b.namespace_value = ns_rec.namespace_value
           AND b.subject = link_rec.subject;

        IF FOUND THEN
            IF existing_binding.side <> 'business' OR existing_binding.local_account_id <> link_rec.principal_id THEN
                conflict_count := conflict_count + 1;
                CONTINUE;
            END IF;
            chosen_binding_id := existing_binding.id;
        ELSE
            chosen_binding_id := gen_random_uuid();
            target_state := CASE WHEN link_rec.status = 'REVOKED' THEN 'REVOKED' ELSE 'QUARANTINED' END;
            -- A revoked or quarantined link may have been active once, so only a waiting one is known never to have been.
            target_ever_active := (link_rec.status <> 'PENDING');

            INSERT INTO public.auth_identity_bindings (
                id, identity_id, side, local_account_id,
                provider_id, provider_revision, namespace_kind, namespace_value, subject,
                state, ever_active, generation, revision, revoked_at
            ) VALUES (
                chosen_binding_id,
                NULL,
                'business',
                link_rec.principal_id,
                link_rec.provider_id,
                ns_rec.provider_revision,
                ns_rec.namespace_kind,
                ns_rec.namespace_value,
                link_rec.subject,
                target_state,
                target_ever_active,
                nextval('public.auth_directory_generation_seq'),
                1,
                CASE WHEN target_state = 'REVOKED' THEN COALESCE(link_rec.revoked_at, NOW()) ELSE NULL END
            );
        END IF;

        -- Email-less legacy Business links stay individually QUARANTINED (or REVOKED if already revoked).
        UPDATE business_auth.identity_links
           SET auth_binding_id = chosen_binding_id,
               auth_binding_side = 'business',
               namespace_kind = ns_rec.namespace_kind,
               status = CASE WHEN status = 'REVOKED' THEN 'REVOKED' ELSE 'QUARANTINED' END,
               updated_at = NOW()
         WHERE id = link_rec.id;

        UPDATE public.auth_directory_inventory
           SET provider_id = link_rec.provider_id,
               provider_revision = ns_rec.provider_revision,
               namespace_kind = ns_rec.namespace_kind,
               namespace_value = ns_rec.namespace_value,
               binding_id = chosen_binding_id,
               disposition = 'QUARANTINED_NO_EMAIL',
               conflict_detail = NULL,
               updated_at = NOW()
         WHERE inventory_generation = readiness.inventory_generation
           AND source_kind = 'business_identity_link'
           AND source_id = link_rec.id;
    END LOOP;

    IF unmapped_count > 0 OR conflict_count > 0 OR missing_count > 0 THEN
        RAISE EXCEPTION 'business_auth V3 backfill stopped: % unmapped namespace(s), % disputed row(s), % unstaged link(s); public readiness remains HELD',
            unmapped_count, conflict_count, missing_count;
    END IF;
END
$backfill$;

-- Enforce non-defaulted shared binding reference and composite FK on every bound Business link.
ALTER TABLE business_auth.identity_links
    ALTER COLUMN auth_binding_id SET NOT NULL,
    ALTER COLUMN auth_binding_side SET NOT NULL,
    ALTER COLUMN namespace_kind SET NOT NULL,
    ADD CONSTRAINT uq_business_identity_links_auth_binding UNIQUE (auth_binding_id),
    ADD CONSTRAINT chk_business_identity_links_binding_side CHECK (auth_binding_side = 'business'),
    ADD CONSTRAINT chk_business_identity_links_ns_kind CHECK (namespace_kind = 'oidc_issuer'),
    ADD CONSTRAINT fk_business_identity_links_binding FOREIGN KEY (
        auth_binding_id, auth_binding_side, principal_id, namespace_kind, issuer, subject
    ) REFERENCES public.auth_identity_bindings (
        id, side, local_account_id, namespace_kind, namespace_value, subject
    ) ON DELETE RESTRICT;

-- ---------------------------------------------------------------------------
-- 4. Least-privilege grants for new business_auth tables
-- ---------------------------------------------------------------------------

REVOKE ALL ON TABLE
    business_auth.identity_link_intents,
    business_auth.identity_link_attempts
FROM PUBLIC, "${runtimeRole}";

GRANT SELECT, INSERT, UPDATE ON TABLE
    business_auth.identity_link_intents,
    business_auth.identity_link_attempts
TO "${runtimeRole}";
