-- =============================================================================
-- V78 — Shared human login directory, provider namespaces, readiness,
-- legacy inventory and legacy registration record (#1337, implementation §2.2,
-- metadata-db.md §4.90–§4.95 / §5A)
--
-- Always-on environment-local tables in `public`, applied on both standalone
-- and Business-enabled installations under V70's privilege split. One row
-- trigger only (section 13: no provider is inserted under, or renamed to, a
-- reserved name), no foreign keys into `business_auth`, TIMESTAMPTZ only,
-- `_json` suffix on JSONB columns, explicitly named constraints and indexes.
--
-- Cutover invariant:
--   1. Public V78 stages legacy human `public.users` and (if present) legacy
--      `business_auth.identity_links` into `public.auth_directory_inventory`
--      and commits `public.auth_directory_readiness.phase = 'HELD'`.
--   2. No pre-migration direct human INSERT into `public.users` can succeed
--      once V78 commits: `auth_identity_id` and `auth_identity_side` have no
--      default and are enforced by `chk_users_human_auth_identity` (added NOT
--      VALID so disputed legacy rows stay for repair; validated at READY) and
--      the composite FK `fk_users_auth_identity`.
--   3. Only the migration principal can transition `auth_directory_readiness`
--      from `HELD` to `READY` after import and reconciliation (the runtime
--      role holds SELECT on `auth_directory_readiness`,
--      `auth_directory_inventory` and `auth_directory_legacy_registrations`,
--      plus UPDATE of the pinned readiness key, which `SELECT ... FOR SHARE`
--      needs).
-- =============================================================================

CREATE SEQUENCE public.auth_directory_generation_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;

-- ---------------------------------------------------------------------------
-- 1. Provider identity namespaces (keyed by provider and trust revision)
-- ---------------------------------------------------------------------------

CREATE TABLE public.auth_provider_namespaces (
    provider_id       UUID        NOT NULL,
    provider_revision BIGINT      NOT NULL,
    namespace_kind    TEXT        NOT NULL,
    namespace_value   TEXT        NOT NULL,
    subject_rule_id   TEXT        NOT NULL,
    evidence_revision TEXT        NOT NULL,
    state             TEXT        NOT NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_auth_provider_namespaces PRIMARY KEY (provider_id, provider_revision),
    CONSTRAINT fk_auth_provider_namespaces_provider FOREIGN KEY (provider_id)
        REFERENCES public.auth_providers (id) ON DELETE RESTRICT,
    CONSTRAINT chk_auth_provider_namespaces_rev CHECK (provider_revision >= 1),
    CONSTRAINT chk_auth_provider_namespaces_kind CHECK (
        namespace_kind IN ('oidc_issuer', 'oauth2_provider', 'unclassified')
    ),
    CONSTRAINT chk_auth_provider_namespaces_value CHECK (
        (state = 'VERIFIED' AND namespace_kind IN ('oidc_issuer', 'oauth2_provider')
            AND btrim(namespace_value) <> '' AND char_length(namespace_value) <= 512)
        OR (state IN ('DISPUTED', 'QUARANTINED') AND char_length(namespace_value) <= 512)
    ),
    CONSTRAINT chk_auth_provider_namespaces_rule CHECK (
        btrim(subject_rule_id) <> '' AND char_length(subject_rule_id) <= 128
    ),
    CONSTRAINT chk_auth_provider_namespaces_evidence CHECK (
        btrim(evidence_revision) <> '' AND char_length(evidence_revision) <= 256
    ),
    CONSTRAINT chk_auth_provider_namespaces_state CHECK (
        state IN ('VERIFIED', 'DISPUTED', 'QUARANTINED')
    )
);

CREATE INDEX idx_auth_provider_namespaces_verified_ns
    ON public.auth_provider_namespaces (namespace_kind, namespace_value)
    WHERE state = 'VERIFIED';

-- ---------------------------------------------------------------------------
-- 2. Shared human login directory (unconditional normalized email uniqueness)
-- ---------------------------------------------------------------------------

CREATE TABLE public.auth_identities (
    id               UUID        NOT NULL,
    normalized_email TEXT        NOT NULL,
    side             TEXT        NOT NULL,
    local_account_id UUID        NOT NULL,
    state            TEXT        NOT NULL,
    ever_active      BOOLEAN     NOT NULL DEFAULT FALSE,
    generation       BIGINT      NOT NULL DEFAULT 1,
    revision         BIGINT      NOT NULL DEFAULT 1,
    intent_id        UUID        NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    revoked_at       TIMESTAMPTZ NULL,

    CONSTRAINT pk_auth_identities PRIMARY KEY (id),
    CONSTRAINT uq_auth_identities_email UNIQUE (normalized_email),
    CONSTRAINT uq_auth_identities_id_side_owner_email UNIQUE (id, side, local_account_id, normalized_email),
    CONSTRAINT uq_auth_identities_id_side_owner UNIQUE (id, side, local_account_id),
    CONSTRAINT chk_auth_identities_side CHECK (side IN ('system', 'business')),
    CONSTRAINT chk_auth_identities_state CHECK (
        state IN ('PENDING', 'ACTIVE', 'DISABLED', 'QUARANTINED', 'REVOKED')
    ),
    CONSTRAINT chk_auth_identities_email_format CHECK (
        normalized_email = lower(btrim(normalized_email))
        AND btrim(normalized_email) <> ''
        AND char_length(normalized_email) <= 320
        AND position('@' IN normalized_email) > 1
        AND position('@' IN substring(normalized_email FROM position('@' IN normalized_email) + 1)) = 0
        AND char_length(substring(normalized_email FROM position('@' IN normalized_email) + 1)) > 0
        AND normalized_email !~ '[[:space:][:cntrl:]]'
        AND normalized_email <> 'system@system.invalid'
        AND right(normalized_email, 13) <> '@keys.invalid'
    ),
    CONSTRAINT chk_auth_identities_ever_active CHECK (
        (state = 'ACTIVE' AND ever_active)
        OR (state = 'PENDING' AND NOT ever_active)
        OR state IN ('DISABLED', 'QUARANTINED', 'REVOKED')
    ),
    CONSTRAINT chk_auth_identities_revoked CHECK (
        (state = 'REVOKED' AND revoked_at IS NOT NULL)
        OR (state <> 'REVOKED' AND revoked_at IS NULL)
    ),
    CONSTRAINT chk_auth_identities_generation CHECK (generation >= 1),
    CONSTRAINT chk_auth_identities_revision CHECK (revision >= 1)
);

-- One canonical System login email per System human account.
CREATE UNIQUE INDEX uq_auth_identities_system_owner
    ON public.auth_identities (local_account_id)
    WHERE side = 'system';

CREATE INDEX idx_auth_identities_side_owner
    ON public.auth_identities (side, local_account_id);

-- ---------------------------------------------------------------------------
-- 3. Shared credential bindings (unconditional canonical namespace + subject)
-- ---------------------------------------------------------------------------

CREATE TABLE public.auth_identity_bindings (
    id                UUID        NOT NULL,
    identity_id       UUID        NULL,
    side              TEXT        NOT NULL,
    local_account_id  UUID        NOT NULL,
    provider_id       UUID        NOT NULL,
    provider_revision BIGINT      NOT NULL,
    namespace_kind    TEXT        NOT NULL,
    namespace_value   TEXT        NOT NULL,
    subject           TEXT        NOT NULL,
    state             TEXT        NOT NULL,
    ever_active       BOOLEAN     NOT NULL DEFAULT FALSE,
    generation        BIGINT      NOT NULL DEFAULT 1,
    revision          BIGINT      NOT NULL DEFAULT 1,
    intent_id         UUID        NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    revoked_at        TIMESTAMPTZ NULL,

    CONSTRAINT pk_auth_identity_bindings PRIMARY KEY (id),
    CONSTRAINT uq_auth_identity_bindings_namespace_subject UNIQUE (namespace_kind, namespace_value, subject),
    CONSTRAINT uq_auth_identity_bindings_business_ref UNIQUE (
        id, side, local_account_id, namespace_kind, namespace_value, subject
    ),
    CONSTRAINT fk_auth_identity_bindings_identity FOREIGN KEY (identity_id, side, local_account_id)
        REFERENCES public.auth_identities (id, side, local_account_id) ON DELETE RESTRICT,
    CONSTRAINT fk_auth_identity_bindings_provider FOREIGN KEY (provider_id)
        REFERENCES public.auth_providers (id) ON DELETE RESTRICT,
    CONSTRAINT chk_auth_identity_bindings_side CHECK (side IN ('system', 'business')),
    CONSTRAINT chk_auth_identity_bindings_ns_kind CHECK (namespace_kind IN ('oidc_issuer', 'oauth2_provider')),
    CONSTRAINT chk_auth_identity_bindings_ns_val CHECK (
        btrim(namespace_value) <> '' AND char_length(namespace_value) <= 512
    ),
    CONSTRAINT chk_auth_identity_bindings_subject CHECK (
        btrim(subject) <> '' AND char_length(subject) <= 512
    ),
    CONSTRAINT chk_auth_identity_bindings_state CHECK (
        state IN ('PENDING', 'ACTIVE', 'DISABLED', 'QUARANTINED', 'REVOKED')
    ),
    CONSTRAINT chk_auth_identity_bindings_identity CHECK (
        state IN ('QUARANTINED', 'REVOKED') OR identity_id IS NOT NULL
    ),
    CONSTRAINT chk_auth_identity_bindings_ever_active CHECK (
        (state = 'ACTIVE' AND ever_active)
        OR (state = 'PENDING' AND NOT ever_active)
        OR state IN ('DISABLED', 'QUARANTINED', 'REVOKED')
    ),
    CONSTRAINT chk_auth_identity_bindings_revoked CHECK (
        (state = 'REVOKED' AND revoked_at IS NOT NULL)
        OR (state <> 'REVOKED' AND revoked_at IS NULL)
    ),
    CONSTRAINT chk_auth_identity_bindings_provider_rev CHECK (provider_revision >= 1),
    CONSTRAINT chk_auth_identity_bindings_generation CHECK (generation >= 1),
    CONSTRAINT chk_auth_identity_bindings_revision CHECK (revision >= 1)
);

-- Single active external binding per System human (tombstoned REVOKED rows stay for non-reassignment).
CREATE UNIQUE INDEX uq_auth_identity_bindings_system_active
    ON public.auth_identity_bindings (local_account_id)
    WHERE side = 'system' AND state = 'ACTIVE';

CREATE INDEX idx_auth_identity_bindings_side_owner
    ON public.auth_identity_bindings (side, local_account_id);

CREATE INDEX idx_auth_identity_bindings_provider
    ON public.auth_identity_bindings (provider_id, state);

CREATE INDEX idx_auth_identity_bindings_identity
    ON public.auth_identity_bindings (identity_id)
    WHERE identity_id IS NOT NULL;

-- ---------------------------------------------------------------------------
-- 4. Readiness singleton and legacy inventory staging
-- ---------------------------------------------------------------------------

CREATE TABLE public.auth_directory_readiness (
    singleton_key           SMALLINT    NOT NULL DEFAULT 1,
    schema_version          INTEGER     NOT NULL DEFAULT 78,
    phase                   TEXT        NOT NULL,
    inventory_generation    BIGINT      NOT NULL DEFAULT 1,
    checkpoint              TEXT        NOT NULL,
    baseline_identity_digest TEXT     NOT NULL,
    expected_system_count   BIGINT      NOT NULL DEFAULT 0,
    observed_system_count   BIGINT      NOT NULL DEFAULT 0,
    expected_business_count BIGINT      NOT NULL DEFAULT 0,
    observed_business_count BIGINT      NOT NULL DEFAULT 0,
    outstanding_conflicts   BIGINT      NOT NULL DEFAULT 0,
    quarantined_count       BIGINT      NOT NULL DEFAULT 0,
    business_schema_detected BOOLEAN    NOT NULL DEFAULT FALSE,
    -- Signs of an earlier Business installation were staged without its link relation; nothing clears this (#1337 r4 E4).
    business_inventory_missing BOOLEAN  NOT NULL DEFAULT FALSE,
    hold_reason             TEXT        NULL,
    revision                BIGINT      NOT NULL DEFAULT 1,
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_auth_directory_readiness PRIMARY KEY (singleton_key),
    CONSTRAINT chk_auth_directory_readiness_singleton CHECK (singleton_key = 1),
    CONSTRAINT chk_auth_directory_readiness_schema CHECK (schema_version >= 78),
    CONSTRAINT chk_auth_directory_readiness_phase CHECK (phase IN ('HELD', 'READY')),
    CONSTRAINT chk_auth_directory_readiness_gen CHECK (inventory_generation >= 1),
    CONSTRAINT chk_auth_directory_readiness_checkpoint CHECK (
        btrim(checkpoint) <> '' AND char_length(checkpoint) <= 128
    ),
    CONSTRAINT chk_auth_directory_readiness_counts CHECK (
        expected_system_count >= 0
        AND observed_system_count >= 0
        AND expected_business_count >= 0
        AND observed_business_count >= 0
        AND outstanding_conflicts >= 0
        AND quarantined_count >= 0
    ),
    CONSTRAINT chk_auth_directory_readiness_consistency CHECK (
        (
            phase = 'READY'
            AND outstanding_conflicts = 0
            AND expected_system_count = observed_system_count
            AND expected_business_count = observed_business_count
            AND hold_reason IS NULL
        )
        OR (
            phase = 'HELD'
            AND hold_reason IS NOT NULL
            AND btrim(hold_reason) <> ''
            AND char_length(hold_reason) <= 256
        )
    ),
    CONSTRAINT chk_auth_directory_readiness_rev CHECK (revision >= 1)
);

CREATE TABLE public.auth_directory_inventory (
    inventory_generation BIGINT      NOT NULL,
    source_kind          TEXT        NOT NULL,
    source_id            UUID        NOT NULL,
    side                 TEXT        NOT NULL,
    owner_id             UUID        NOT NULL,
    normalized_email     TEXT        NULL,
    raw_issuer           TEXT        NULL,
    provider_id          UUID        NULL,
    provider_revision    BIGINT      NULL,
    namespace_kind       TEXT        NULL,
    namespace_value      TEXT        NULL,
    raw_subject          TEXT        NULL,
    identity_id          UUID        NULL,
    binding_id           UUID        NULL,
    disposition          TEXT        NOT NULL,
    conflict_detail      TEXT        NULL,
    revision             BIGINT      NOT NULL DEFAULT 1,
    -- The latest repair decision of this row. Runtime holds SELECT only, so these columns, not the audit row they name,
    -- are the authority the reconciliation accepts (#1337 r4 E6; docs/metadata-db.md §7.17).
    decision_audit_id             UUID   NULL,
    decision_revision             BIGINT NULL,
    decision_previous_disposition TEXT   NULL,
    decision_outcome              TEXT   NULL,
    -- The credential a repair accepted for a link or a person whose live row names another one than was staged (#1337 r11 D4,
    -- r13 M2): a link's issuer and subject, or a person's users.provider (the registration) and provider_subject. The staged
    -- raw_issuer/raw_subject stay the checkpoint's observation; only this decision admits the live pair.
    decision_accepted_issuer      TEXT   NULL,
    decision_accepted_subject     TEXT   NULL,
    -- The credential V78 (or the checkpoint row a restore puts back) found on the source. Written once, at staging, and by no
    -- repair and no reconciliation: raw_issuer/raw_subject may be repaired, this pair stays reserved (#1337 r14 N1).
    witnessed_issuer     TEXT        NULL,
    witnessed_subject    TEXT        NULL,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_auth_directory_inventory PRIMARY KEY (inventory_generation, source_kind, source_id),
    CONSTRAINT chk_auth_directory_inventory_gen CHECK (inventory_generation >= 1),
    CONSTRAINT chk_auth_directory_inventory_kind CHECK (
        source_kind IN ('system_user', 'business_identity_link')
    ),
    CONSTRAINT chk_auth_directory_inventory_side CHECK (side IN ('system', 'business')),
    CONSTRAINT chk_auth_directory_inventory_disp CHECK (
        disposition IN (
            'STAGED',
            'RECONCILED',
            'QUARANTINED_NO_EMAIL',
            'CONFLICT_DUPLICATE_CREDENTIAL',
            'CONFLICT_DUPLICATE_EMAIL',
            'CONFLICT_UNMAPPED_NAMESPACE',
            'CONFLICT_DISPUTED_NAMESPACE',
            'CONFLICT_RESERVED_EMAIL',
            'CONFLICT_UNREPRESENTABLE_EMAIL',
            'CONFLICT_UNREPRESENTABLE_CREDENTIAL',
            'CONFLICT_AMBIGUOUS_OWNER'
        )
    ),
    CONSTRAINT chk_auth_directory_inventory_decision CHECK (
        num_nonnulls(decision_audit_id, decision_revision, decision_previous_disposition, decision_outcome) = 0
        OR (
            num_nonnulls(decision_audit_id, decision_revision, decision_previous_disposition, decision_outcome) = 4
            AND decision_outcome IN ('released', 'source_removed')
        )
    ),
    CONSTRAINT chk_auth_directory_inventory_accepted CHECK (
        num_nonnulls(decision_accepted_issuer, decision_accepted_subject) = 0
        OR (
            num_nonnulls(decision_accepted_issuer, decision_accepted_subject) = 2
            AND decision_outcome IS NOT DISTINCT FROM 'released'
        )
    ),
    CONSTRAINT chk_auth_directory_inventory_rev CHECK (revision >= 1)
);

CREATE INDEX idx_auth_directory_inventory_disp
    ON public.auth_directory_inventory (inventory_generation, disposition);

-- ---------------------------------------------------------------------------
-- 4a. Legacy registration record (#1337 r16 W1)
--
-- Maps a legacy registration ID stored on upgraded `public.users` / inventory
-- rows to the provider row and verified namespace it represented at cutover
-- (written once by the first reconciliation pass) or by an audited operator
-- repair decision (docs/metadata-db.md §7.17 block H). Runtime holds SELECT
-- only; no block or script updates or deletes a row.
-- ---------------------------------------------------------------------------

CREATE TABLE public.auth_directory_legacy_registrations (
    registration_id   TEXT        NOT NULL,
    provider_id       UUID        NOT NULL,
    provider_revision BIGINT      NOT NULL,
    namespace_kind    TEXT        NOT NULL,
    namespace_value   TEXT        NOT NULL,
    source            TEXT        NOT NULL,
    decision_audit_id UUID        NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_auth_directory_legacy_registrations PRIMARY KEY (registration_id),
    CONSTRAINT fk_auth_directory_legacy_registrations_provider FOREIGN KEY (provider_id)
        REFERENCES public.auth_providers (id) ON DELETE RESTRICT,
    -- A reserved name is recorded only by the operator (block H): the cutover copy never records one (#1337 r17 X3 rule 3).
    CONSTRAINT chk_auth_directory_legacy_registrations_id CHECK (
        btrim(registration_id) <> ''
        AND char_length(registration_id) <= 128
        AND (registration_id NOT IN ('bootstrap', 'local') OR source = 'operator')
    ),
    CONSTRAINT chk_auth_directory_legacy_registrations_provider_rev CHECK (provider_revision >= 1),
    CONSTRAINT chk_auth_directory_legacy_registrations_ns_kind CHECK (
        namespace_kind IN ('oidc_issuer', 'oauth2_provider')
    ),
    CONSTRAINT chk_auth_directory_legacy_registrations_ns_val CHECK (
        btrim(namespace_value) <> '' AND char_length(namespace_value) <= 512
    ),
    CONSTRAINT chk_auth_directory_legacy_registrations_source CHECK (
        source IN ('cutover', 'operator')
    ),
    CONSTRAINT chk_auth_directory_legacy_registrations_decision CHECK (
        (source = 'cutover' AND decision_audit_id IS NULL)
        OR (source = 'operator' AND decision_audit_id IS NOT NULL)
    )
);

-- ---------------------------------------------------------------------------
-- 5. Append-only directory audit log
-- ---------------------------------------------------------------------------

CREATE TABLE public.auth_directory_audit (
    id                UUID        NOT NULL,
    correlation_id    UUID        NOT NULL,
    actor_side        TEXT        NOT NULL,
    actor_id          TEXT        NOT NULL,
    action            TEXT        NOT NULL,
    target_side       TEXT        NULL,
    target_account_id UUID        NULL,
    identity_id       UUID        NULL,
    binding_id        UUID        NULL,
    generation        BIGINT      NULL,
    before_revision   BIGINT      NULL,
    after_revision    BIGINT      NULL,
    outcome           TEXT        NOT NULL,
    reason_code       TEXT        NOT NULL,
    details_json      JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_auth_directory_audit PRIMARY KEY (id),
    CONSTRAINT chk_auth_directory_audit_actor_side CHECK (actor_side IN ('system', 'business', 'migration')),
    CONSTRAINT chk_auth_directory_audit_actor_id CHECK (btrim(actor_id) <> '' AND char_length(actor_id) <= 256),
    CONSTRAINT chk_auth_directory_audit_action CHECK (btrim(action) <> '' AND char_length(action) <= 128),
    CONSTRAINT chk_auth_directory_audit_target_side CHECK (
        target_side IS NULL OR target_side IN ('system', 'business')
    ),
    CONSTRAINT chk_auth_directory_audit_outcome CHECK (
        outcome IN ('ALLOWED', 'PENDING', 'CONFLICT', 'DENIED', 'IMPAIRED', 'RELEASED', 'HELD', 'READY')
    ),
    CONSTRAINT chk_auth_directory_audit_reason CHECK (
        btrim(reason_code) <> '' AND char_length(reason_code) <= 128
    ),
    CONSTRAINT chk_auth_directory_audit_details CHECK (jsonb_typeof(details_json) = 'object')
);

CREATE INDEX idx_auth_directory_audit_created
    ON public.auth_directory_audit (created_at DESC, id);

CREATE INDEX idx_auth_directory_audit_correlation
    ON public.auth_directory_audit (correlation_id);

-- ---------------------------------------------------------------------------
-- 6. Extend public.users and public.member_mfa_challenges
-- ---------------------------------------------------------------------------

ALTER TABLE public.users
    ADD COLUMN auth_identity_id   UUID NULL,
    ADD COLUMN auth_identity_side TEXT NULL;

ALTER TABLE public.member_mfa_challenges
    ADD COLUMN auth_binding_id       UUID   NULL,
    ADD COLUMN auth_binding_revision BIGINT NULL,
    ADD CONSTRAINT chk_member_mfa_challenges_binding_pin CHECK (
        (auth_binding_id IS NULL AND auth_binding_revision IS NULL)
        OR (auth_binding_id IS NOT NULL AND auth_binding_revision IS NOT NULL AND auth_binding_revision >= 1)
    );

-- ---------------------------------------------------------------------------
-- 6a. The login key of a legacy address (#1337 r11 D8)
--
-- The key must equal the application's LoginEmailNormalizer (Kotlin trim(), then lowercase under Locale.ROOT) whatever the
-- database collation is, so PostgreSQL's btrim default (spaces only) and lower (the collation's rules) decide nothing. The
-- address is trimmed of exactly the characters Kotlin trim() removes (TAB, LF, VT, FF, CR, 0x1C to 0x1F, space, and the
-- Unicode spaces and separators named below); then A to Z and the Kelvin sign U+212A, the only other character whose lower
-- case is ASCII, are lowercased by translate (r14 N4). A result that is ASCII is the live key. Any other address has no key
-- here (NULL), which therefore means that its live key is certainly not ASCII: it is held for the audited repair, which
-- sets the proved key, and is never keyed with another spelling.
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.auth_legacy_login_email_key(raw TEXT) RETURNS TEXT
    LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE
AS $key$
    SELECT CASE WHEN live.key COLLATE "C" ~ '^[\x01-\x7f]*$' THEN live.key END
      FROM (
          SELECT translate(
                     btrim(
                         raw,
                         E'\t\n\x0b\f\r\x1c\x1d\x1e\x1f \u00a0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007'
                             || E'\u2008\u2009\u200a\u2028\u2029\u202f\u205f\u3000'
                     ),
                     E'ABCDEFGHIJKLMNOPQRSTUVWXYZ\u212a',
                     'abcdefghijklmnopqrstuvwxyzk'
                 ) AS key
      ) live
$key$;

REVOKE ALL ON FUNCTION public.auth_legacy_login_email_key(TEXT) FROM PUBLIC, "${runtimeRole}";
-- The runtime claim reads a placeholder through section 6b, which keys both sides with this function. It reads nothing.
GRANT EXECUTE ON FUNCTION public.auth_legacy_login_email_key(TEXT) TO "${runtimeRole}";

-- ---------------------------------------------------------------------------
-- 6b. The one definition of a placeholder login (#1337 r17 X3 rule 2)
--
-- A placeholder is a login the system itself writes: the seeded or reserved bootstrap person, an admin-created local
-- account, an identity reset and repair block C all store `bootstrap` or `local` with the person's own address as the
-- subject. So a login is a placeholder only when its name is `bootstrap` or `local`, its subject is the row's own address,
-- and no provider carries that name. The address is compared as stored, or under the key of section 6a, because V78 writes
-- the key over an undisputed person's stored address (section 7) and leaves the subject as the old binary wrote it. Any
-- other login with one of the two names is an external credential like every other (rule 3): it is staged, reserved and
-- resolved only through the legacy registration record. Every test of the two names in V78, the reconciliation script and
-- the runtime claim calls this function.
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.auth_directory_placeholder_login(login_issuer TEXT, login_subject TEXT, login_address TEXT)
    RETURNS BOOLEAN
    LANGUAGE sql STABLE
    SET search_path = pg_catalog
AS $placeholder$
    SELECT COALESCE(
               login_issuer IN ('bootstrap', 'local')
               AND (
                   login_subject = login_address
                   OR public.auth_legacy_login_email_key(login_subject) = public.auth_legacy_login_email_key(login_address)
               )
               AND NOT EXISTS (SELECT 1 FROM public.auth_providers p WHERE p.registration_id = login_issuer),
               FALSE
           )
$placeholder$;

REVOKE ALL ON FUNCTION public.auth_directory_placeholder_login(TEXT, TEXT, TEXT) FROM PUBLIC, "${runtimeRole}";
GRANT EXECUTE ON FUNCTION public.auth_directory_placeholder_login(TEXT, TEXT, TEXT) TO "${runtimeRole}";

-- ---------------------------------------------------------------------------
-- 7. Stage legacy inventory, classify disputed addresses, backfill the rest, commit HELD
--
-- Every legacy human is staged before anything is validated (#1337 A.1, r3 D1, r4 E1). A reserved address, an address
-- that two people normalize to, or an address or external subject the directory's own CHECKs refuse, is staged with its
-- conflict and gets no directory row; its stored values are left byte for byte as they were. No winner is chosen: only the audited repair in docs/metadata-db.md §7.17 moves such a row.
-- Provider namespaces are NOT written here: the start-up backfill writes them with the reviewed adapter (r3 D2).
-- ---------------------------------------------------------------------------

DO $stage$
DECLARE
    system_total      BIGINT := 0;
    system_reconciled BIGINT := 0;
    disputed_rows     BIGINT := 0;
    business_exists   BOOLEAN := FALSE;
    business_evidence BOOLEAN := FALSE;
    business_total    BIGINT := 0;
BEGIN
    -- Stage every legacy human, with the key its address normalizes to (NULL: a key outside ASCII, held below).
    INSERT INTO public.auth_directory_inventory (
        inventory_generation, source_kind, source_id, side, owner_id,
        normalized_email, raw_issuer, raw_subject, witnessed_issuer, witnessed_subject, disposition
    )
    SELECT 1,
           'system_user',
           u.id,
           'system',
           u.id,
           public.auth_legacy_login_email_key(u.email),
           u.provider,
           u.provider_subject,
           u.provider,
           u.provider_subject,
           'STAGED'
      FROM public.users u
     WHERE u.kind = 'human';

    GET DIAGNOSTICS system_total = ROW_COUNT;

    -- A reserved service or key address on a person is disputed.
    UPDATE public.auth_directory_inventory
       SET disposition = 'CONFLICT_RESERVED_EMAIL',
           conflict_detail = 'reserved address on a person',
           updated_at = NOW()
     WHERE inventory_generation = 1
       AND source_kind = 'system_user'
       AND (normalized_email = 'system@system.invalid' OR right(normalized_email, 13) = '@keys.invalid');

    -- An address whose live key is not ASCII has none the database can compute without its collation (r11 D8, r14 N4): held
    -- for the repair. A spelling whose live key is ASCII is keyed above and compared with every other address below.
    UPDATE public.auth_directory_inventory
       SET disposition = 'CONFLICT_UNREPRESENTABLE_EMAIL',
           conflict_detail = 'non-ASCII address held for repair',
           updated_at = NOW()
     WHERE inventory_generation = 1
       AND source_kind = 'system_user'
       AND disposition = 'STAGED'
       AND normalized_email IS NULL;

    -- An address outside chk_auth_identities_email_format (the old schema had no format rule) can not become a directory row.
    UPDATE public.auth_directory_inventory
       SET disposition = 'CONFLICT_UNREPRESENTABLE_EMAIL',
           conflict_detail = 'address the directory can not hold',
           updated_at = NOW()
     WHERE inventory_generation = 1
       AND source_kind = 'system_user'
       AND disposition = 'STAGED'
       AND NOT (
           normalized_email = lower(btrim(normalized_email))
           AND btrim(normalized_email) <> ''
           AND char_length(normalized_email) <= 320
           AND position('@' IN normalized_email) > 1
           AND position('@' IN substring(normalized_email FROM position('@' IN normalized_email) + 1)) = 0
           AND char_length(substring(normalized_email FROM position('@' IN normalized_email) + 1)) > 0
           AND normalized_email !~ '[[:space:][:cntrl:]]'
       );

    -- Two people whose addresses normalize to one are both disputed, and so is a person whose address a service or system
    -- row already stores.
    UPDATE public.auth_directory_inventory inv
       SET disposition = 'CONFLICT_DUPLICATE_EMAIL',
           conflict_detail = 'address shared after normalization',
           updated_at = NOW()
     WHERE inv.inventory_generation = 1
       AND inv.source_kind = 'system_user'
       AND inv.disposition = 'STAGED'
       AND (
           inv.normalized_email IN (
               SELECT d.normalized_email
                 FROM public.auth_directory_inventory d
                WHERE d.inventory_generation = 1
                  AND d.source_kind = 'system_user'
                GROUP BY d.normalized_email
               HAVING COUNT(*) > 1
           )
           OR EXISTS (SELECT 1 FROM public.users o WHERE o.kind <> 'human' AND o.email = inv.normalized_email)
       );

    -- An external subject outside chk_auth_identity_bindings_subject can not be bound under any namespace.
    UPDATE public.auth_directory_inventory
       SET disposition = 'CONFLICT_UNREPRESENTABLE_CREDENTIAL',
           conflict_detail = 'subject the directory can not hold',
           updated_at = NOW()
     WHERE inventory_generation = 1
       AND source_kind = 'system_user'
       AND disposition = 'STAGED'
       AND NOT public.auth_directory_placeholder_login(raw_issuer, raw_subject, normalized_email)
       AND NOT (btrim(raw_subject) <> '' AND char_length(raw_subject) <= 512);

    -- Undisputed humans only: store the staged key so the composite FK to normalized_email matches.
    UPDATE public.users u
       SET email = inv.normalized_email,
           updated_at = NOW()
      FROM public.auth_directory_inventory inv
     WHERE inv.inventory_generation = 1
       AND inv.source_kind = 'system_user'
       AND inv.source_id = u.id
       AND inv.disposition = 'STAGED'
       AND u.email <> inv.normalized_email;

    -- Backfill public.auth_identities for every undisputed human.
    INSERT INTO public.auth_identities (
        id, normalized_email, side, local_account_id, state, ever_active, generation, revision
    )
    SELECT gen_random_uuid(),
           u.email,
           'system',
           u.id,
           CASE WHEN u.is_active THEN 'ACTIVE' ELSE 'DISABLED' END,
           TRUE,
           nextval('public.auth_directory_generation_seq'),
           1
      FROM public.users u
      JOIN public.auth_directory_inventory inv
        ON inv.inventory_generation = 1
       AND inv.source_kind = 'system_user'
       AND inv.source_id = u.id
       AND inv.disposition = 'STAGED'
     WHERE u.kind = 'human';

    -- Attach the non-defaulted directory reference onto those humans.
    UPDATE public.users u
       SET auth_identity_id = ai.id,
           auth_identity_side = 'system'
      FROM public.auth_identities ai
     WHERE u.kind = 'human'
       AND ai.side = 'system'
       AND ai.local_account_id = u.id
       AND ai.normalized_email = u.email;

    -- Placeholder humans (section 6b; the stored address is the key by now) are reconciled; every other human, a
    -- `bootstrap` or `local` login that is not a placeholder included, awaits namespace binding reconciliation (r17 X3).
    UPDATE public.auth_directory_inventory inv
       SET identity_id = u.auth_identity_id,
           disposition = CASE
               WHEN public.auth_directory_placeholder_login(u.provider, u.provider_subject, u.email) THEN 'RECONCILED'
               ELSE 'STAGED'
           END,
           updated_at = NOW()
      FROM public.users u
     WHERE inv.inventory_generation = 1
       AND inv.source_kind = 'system_user'
       AND inv.source_id = u.id
       AND inv.disposition = 'STAGED';

    SELECT COUNT(*) FILTER (WHERE disposition = 'RECONCILED'),
           COUNT(*) FILTER (WHERE disposition LIKE 'CONFLICT\_%')
      INTO system_reconciled, disputed_rows
      FROM public.auth_directory_inventory
     WHERE inventory_generation = 1
       AND source_kind = 'system_user';

    -- Stage legacy Business identity links if business_auth.identity_links already exists (V1 or V2).
    -- Any relation of that schema, its Flyway history included, is evidence of an earlier installation (r4 E4).
    business_exists := (pg_catalog.to_regclass('business_auth.identity_links') IS NOT NULL);
    business_evidence := business_exists OR EXISTS (
        SELECT 1
          FROM pg_catalog.pg_class c
          JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname = 'business_auth'
    );
    IF business_exists THEN
        EXECUTE $biz$
            INSERT INTO public.auth_directory_inventory (
                inventory_generation, source_kind, source_id, side, owner_id,
                raw_issuer, raw_subject, witnessed_issuer, witnessed_subject, disposition
            )
            SELECT 1,
                   'business_identity_link',
                   l.id,
                   'business',
                   l.principal_id,
                   l.issuer,
                   l.subject,
                   l.issuer,
                   l.subject,
                   'STAGED'
              FROM business_auth.identity_links l
        $biz$;
        GET DIAGNOSTICS business_total = ROW_COUNT;
    END IF;

    -- The expected counts and the ordered source IDs describe exactly what V78 staged.
    INSERT INTO public.auth_directory_readiness (
        singleton_key,
        schema_version,
        phase,
        inventory_generation,
        checkpoint,
        baseline_identity_digest,
        expected_system_count,
        observed_system_count,
        expected_business_count,
        observed_business_count,
        outstanding_conflicts,
        quarantined_count,
        business_schema_detected,
        business_inventory_missing,
        hold_reason,
        revision
    ) VALUES (
        1,
        78,
        'HELD',
        1,
        'v78_staged',
        (SELECT pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(
                    COALESCE(string_agg(source_kind || ':' || source_id::text, ',' ORDER BY source_kind COLLATE "C", source_id), ''),
                    'UTF8')), 'hex')
           FROM public.auth_directory_inventory
          WHERE inventory_generation = 1),
        system_total,
        system_reconciled,
        business_total,
        0,
        disputed_rows,
        0,
        business_evidence,
        business_evidence AND NOT business_exists,
        CASE
            WHEN business_evidence AND NOT business_exists THEN 'missing_prior_business_inventory'
            WHEN disputed_rows > 0 THEN 'inventory_conflicts_outstanding'
            WHEN business_exists THEN 'awaiting_business_reconciliation'
            ELSE 'awaiting_directory_finalization'
        END,
        1
    );
END
$stage$;

-- ---------------------------------------------------------------------------
-- 8. Trigger-free PostgreSQL constraints on public.users
--
-- The two CHECKs are added NOT VALID: PostgreSQL enforces them on every later INSERT and UPDATE, so a direct human insert
-- without a directory reference fails with SQLSTATE 23514 from this commit on, while a disputed legacy row (staged above,
-- with no directory row) can stay for repair. The reconciliation that reaches READY validates both. A CHECK passes when it
-- is unknown and the MATCH SIMPLE foreign key checks nothing beside a NULL, so the human branch names both columns.
-- ---------------------------------------------------------------------------

ALTER TABLE public.users
    ADD CONSTRAINT chk_users_human_auth_identity CHECK (
        (kind = 'human' AND auth_identity_id IS NOT NULL AND auth_identity_side IS NOT NULL
            AND auth_identity_side = 'system')
        OR (kind IN ('service', 'system') AND auth_identity_id IS NULL AND auth_identity_side IS NULL)
    ) NOT VALID,
    ADD CONSTRAINT chk_users_human_reserved_email CHECK (
        kind <> 'human'
        OR (
            lower(btrim(email)) <> 'system@system.invalid'
            AND right(lower(btrim(email)), 13) <> '@keys.invalid'
        )
    ) NOT VALID,
    ADD CONSTRAINT uq_users_auth_identity_id UNIQUE (auth_identity_id),
    ADD CONSTRAINT fk_users_auth_identity FOREIGN KEY (auth_identity_id, auth_identity_side, id, email)
        REFERENCES public.auth_identities (id, side, local_account_id, normalized_email)
        ON DELETE RESTRICT;

-- ---------------------------------------------------------------------------
-- 9. Least-privilege grants under V70's metadata privilege split
-- ---------------------------------------------------------------------------

REVOKE ALL ON TABLE
    public.auth_provider_namespaces,
    public.auth_identities,
    public.auth_identity_bindings,
    public.auth_directory_readiness,
    public.auth_directory_inventory,
    public.auth_directory_legacy_registrations,
    public.auth_directory_audit
FROM PUBLIC, "${runtimeRole}";

-- Provider namespaces: runtime may read, insert and update; no DELETE/TRUNCATE.
GRANT SELECT, INSERT, UPDATE ON TABLE
    public.auth_provider_namespaces
TO "${runtimeRole}";

-- Directory and bindings: runtime may read, insert, update, and delete never-active aborted reservations; no TRUNCATE.
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
    public.auth_identities,
    public.auth_identity_bindings
TO "${runtimeRole}";

-- Readiness, legacy inventory and legacy registration record: READ-ONLY for runtime; ONLY the migration principal may write.
GRANT SELECT ON TABLE
    public.auth_directory_readiness,
    public.auth_directory_inventory,
    public.auth_directory_legacy_registrations
TO "${runtimeRole}";

-- A directory writer holds the readiness row FOR SHARE, and PostgreSQL requires UPDATE on at least one column for that
-- lock. singleton_key is pinned to 1 by its CHECK, so this grant allows the lock and changes no value, phase or count.
GRANT UPDATE (singleton_key) ON TABLE
    public.auth_directory_readiness
TO "${runtimeRole}";

-- Directory audit: append-only for runtime.
GRANT SELECT, INSERT ON TABLE
    public.auth_directory_audit
TO "${runtimeRole}";

REVOKE ALL ON SEQUENCE public.auth_directory_generation_seq FROM PUBLIC, "${runtimeRole}";
GRANT SELECT, USAGE ON SEQUENCE public.auth_directory_generation_seq TO "${runtimeRole}";


-- ---------------------------------------------------------------------------
-- 10. Legacy inventory facts shared by the two migration-only binding steps.
--     Both callers hold the readiness row FOR UPDATE and exclude runtime writers.
--
--     Every staged row is proven on every call, whatever its disposition (r7 H1): its source is present and, once it
--     is settled with a binding, that binding still names the same owner and credential; or an accepted decision
--     removed the source. The binding's state is not compared: a disabled or revoked login keeps its binding.
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.auth_directory_inventory_facts(
    readiness public.auth_directory_readiness,
    backfilling_business BOOLEAN
) RETURNS TABLE (
    business_exists BOOLEAN,
    business_v3_present BOOLEAN,
    inventory_lost BOOLEAN,
    gone_links UUID[],
    present_sys BIGINT,
    present_biz BIGINT,
    baseline_matches BOOLEAN,
    unaccounted_biz_links BIGINT,
    unaudited_repairs BIGINT,
    missing_sources BIGINT,
    missing_bindings BIGINT,
    cutover_contradicted BOOLEAN,
    is_complete BOOLEAN
)
LANGUAGE plpgsql STABLE
SET search_path = pg_catalog
AS $inventory$
DECLARE
    identity_digest TEXT;
    unproven_registrations BIGINT;
BEGIN
    -- A replacement relation for Business links V78 could never inventory is not the original inventory.
    business_exists := to_regclass('business_auth.identity_links') IS NOT NULL AND NOT readiness.business_inventory_missing;
    inventory_lost := NOT business_exists AND (
        readiness.business_inventory_missing
        OR readiness.business_schema_detected
        OR EXISTS (
            SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'business_auth'
        )
    );
    business_v3_present := FALSE;
    gone_links := '{}';
    unaccounted_biz_links := 0;

    -- The legacy registration record is copied from the registry only on a first pass, and a first pass is proven, never
    -- assumed (#1337 r17 X1): `v78_staged` while anything a committed pass or the runtime after it writes is present is a
    -- contradiction (a partial restore). No row is copied, nothing is bound, the checkpoint stays and the directory holds
    -- (`cutover_state_contradicted`) until the complete installation is restored. Nothing absent ever permits the copy.
    -- V78 itself writes none of these; the provider import, the namespace backfill and the repair blocks write none either.
    cutover_contradicted := readiness.checkpoint = 'v78_staged' AND (
        -- every pass appends one; the runtime audits on either side only after a pass
        EXISTS (
            SELECT 1 FROM public.auth_directory_audit a
             WHERE a.action = 'directory.reconciliation' OR a.actor_side <> 'migration'
        )
        -- the first pass's copy
        OR EXISTS (SELECT 1 FROM public.auth_directory_legacy_registrations lr WHERE lr.source = 'cutover')
        -- a pass binds or tombstones; the runtime binds only after READY; Business V3 binds only after a pass
        OR EXISTS (SELECT 1 FROM public.auth_identity_bindings)
        OR EXISTS (SELECT 1 FROM public.auth_identities ai WHERE ai.side = 'business')
        -- a pass records a binding, a resolved namespace or the provider it judged on a staged row
        OR EXISTS (
            SELECT 1 FROM public.auth_directory_inventory inv
             WHERE inv.inventory_generation = readiness.inventory_generation
               AND (inv.binding_id IS NOT NULL OR inv.namespace_kind IS NOT NULL OR inv.provider_id IS NOT NULL)
        )
        -- Business V3 runs only after a pass
        OR EXISTS (
            SELECT 1 FROM information_schema.columns
             WHERE table_schema = 'business_auth' AND table_name = 'identity_links' AND column_name = 'auth_binding_id'
        )
    );

    IF business_exists THEN
        -- V3 has added columns by the time its own guard runs. During that backfill there can be no enrollment.
        business_v3_present := NOT backfilling_business AND EXISTS (
            SELECT 1 FROM information_schema.columns
             WHERE table_schema = 'business_auth' AND table_name = 'identity_links' AND column_name = 'auth_binding_id'
        );

        EXECUTE $links$
            SELECT COALESCE(array_agg(inv.source_id), '{}')
              FROM public.auth_directory_inventory inv
             WHERE inv.inventory_generation = $1 AND inv.source_kind = 'business_identity_link'
               AND NOT EXISTS (SELECT 1 FROM business_auth.identity_links l WHERE l.id = inv.source_id)
        $links$ INTO gone_links USING readiness.inventory_generation;

        EXECUTE $links$
            SELECT COUNT(*) FROM business_auth.identity_links l
             WHERE NOT EXISTS (
                 SELECT 1 FROM public.auth_directory_inventory inv
                  WHERE inv.inventory_generation = $1 AND inv.source_kind = 'business_identity_link' AND inv.source_id = l.id
             )
        $links$ || CASE
            WHEN business_v3_present
                THEN ' AND NOT EXISTS (SELECT 1 FROM business_auth.identity_link_attempts a WHERE a.link_id = l.id)'
            ELSE ''
        END INTO unaccounted_biz_links USING readiness.inventory_generation;
    END IF;

    WITH staged AS (
        SELECT inv.*,
               CASE inv.source_kind
                   WHEN 'system_user'
                       THEN NOT EXISTS (SELECT 1 FROM public.users u WHERE u.id = inv.source_id AND u.kind = 'human')
                   ELSE NOT business_exists OR inv.source_id = ANY (gone_links)
               END AS source_gone,
               inv.binding_id IS NOT NULL AND NOT EXISTS (
                   SELECT 1 FROM public.auth_identity_bindings b
                    WHERE b.id = inv.binding_id
                      AND b.side = inv.side
                      AND b.local_account_id = inv.owner_id
                      AND b.namespace_kind = inv.namespace_kind
                      AND b.namespace_value = inv.namespace_value
                      AND b.subject = COALESCE(inv.decision_accepted_subject, inv.raw_subject)
               ) AS binding_gone
          FROM public.auth_directory_inventory inv
         WHERE inv.inventory_generation = readiness.inventory_generation
    ), decisions AS (
        SELECT staged.*,
               (revision > 1
                   AND decision_revision IS NOT DISTINCT FROM revision
                   AND (decision_outcome <> 'source_removed' OR source_gone)
                   AND EXISTS (
                       SELECT 1 FROM public.auth_directory_audit a
                        WHERE a.id = staged.decision_audit_id
                          AND a.action = 'directory.repair'
                          AND a.actor_side = 'migration'
                          AND a.details_json ->> 'source_kind' = staged.source_kind
                          AND a.details_json ->> 'source_id' = staged.source_id::text
                          AND a.details_json ->> 'inventory_generation' = staged.inventory_generation::text
                          AND a.details_json ->> 'released_revision' = staged.revision::text
                          AND a.details_json ->> 'previous_disposition' = staged.decision_previous_disposition
                          AND a.details_json ->> 'decision_outcome' = staged.decision_outcome
                          -- An accepted credential is its own decision, for a link (r11 D4) and a person (r13 M2): the plain
                          -- release's record admits none.
                          AND COALESCE(a.details_json ->> 'accepted_link_credential' = 'true', FALSE) =
                              (staged.decision_accepted_subject IS NOT NULL)
                   )) AS accepted_decision
          FROM staged
    )
    SELECT COUNT(*) FILTER (WHERE source_kind = 'system_user'),
           COUNT(*) FILTER (WHERE source_kind = 'business_identity_link'),
           encode(sha256(convert_to(
               COALESCE(string_agg(source_kind || ':' || source_id::text, ',' ORDER BY source_kind COLLATE "C", source_id), ''),
               'UTF8')), 'hex'),
           COUNT(*) FILTER (WHERE (revision > 1 OR decision_accepted_issuer IS NOT NULL OR decision_accepted_subject IS NOT NULL)
                 AND NOT accepted_decision),
           COUNT(*) FILTER (
               WHERE source_gone
                 AND NOT (accepted_decision AND decision_outcome = 'source_removed')
           ),
           COUNT(*) FILTER (
               WHERE disposition IN ('RECONCILED', 'QUARANTINED_NO_EMAIL')
                 AND NOT source_gone
                 AND binding_gone
           )
      INTO present_sys, present_biz, identity_digest, unaudited_repairs, missing_sources, missing_bindings
      FROM decisions;

    -- An operator's row of the legacy registration record counts only with the decision it names (#1337 r17 X2): the
    -- block H audit row, by the migration login, naming the same registration ID, provider and revision. A `cutover` row
    -- has no audit row of its own; X1 above protects it.
    SELECT COUNT(*)
      INTO unproven_registrations
      FROM public.auth_directory_legacy_registrations lr
     WHERE lr.source = 'operator'
       AND NOT EXISTS (
           SELECT 1 FROM public.auth_directory_audit a
            WHERE a.id = lr.decision_audit_id
              AND a.action = 'directory.repair'
              AND a.actor_side = 'migration'
              AND a.details_json ->> 'registration_id' = lr.registration_id
              AND a.details_json ->> 'provider_id' = lr.provider_id::text
              AND a.details_json ->> 'provider_revision' = lr.provider_revision::text
       );
    unaudited_repairs := unaudited_repairs + unproven_registrations;

    baseline_matches := present_sys = readiness.expected_system_count
                        AND present_biz = readiness.expected_business_count
                        AND identity_digest = readiness.baseline_identity_digest;
    is_complete := NOT inventory_lost AND baseline_matches AND NOT cutover_contradicted
                   AND missing_sources = 0 AND missing_bindings = 0
                   AND unaccounted_biz_links = 0 AND unaudited_repairs = 0;
    RETURN NEXT;
END
$inventory$;

REVOKE ALL ON FUNCTION public.auth_directory_inventory_facts(public.auth_directory_readiness, BOOLEAN)
FROM PUBLIC, "${runtimeRole}";

-- ---------------------------------------------------------------------------
-- 11. The external credentials V78 witnessed, by the key that reserves them (#1337 r14 N1, r16 W2)
--
--     One row per staged source, not recorded as gone for good, whose witnessed pair is an external credential the
--     directory can hold (not a placeholder, section 6b) and whose namespace is known:
--       - a person's registration ID is resolved ONLY through `public.auth_directory_legacy_registrations` (the
--         namespace, provider and revision recorded at cutover or by operator block H); no record row, no key here;
--       - a Business link names its issuer itself and joins the OIDC provider whose VERIFIED namespace at its current
--         revision equals that issuer.
--     A witness that has no row here is protected by the reservation rules instead:
--       - an unknown person witness (no row in `public.auth_directory_legacy_registrations`) reserves its subject under
--         every namespace, of any kind, at runtime claim and in the SQL binders (except against a row's own witnessed
--         pair) until block H records its registration or the row settles as `source_removed`;
--       - a keyed person witness whose tombstone has not been written yet refuses claims under its recorded namespace;
--       - a Business link witness refuses claims under its own issuer.
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.auth_directory_witnessed_credentials(generation BIGINT) RETURNS TABLE (
    source_kind TEXT,
    source_id UUID,
    side TEXT,
    owner_id UUID,
    settled BOOLEAN,
    provider_id UUID,
    provider_revision BIGINT,
    namespace_kind TEXT,
    namespace_value TEXT,
    subject TEXT
)
LANGUAGE sql STABLE
SET search_path = pg_catalog
AS $witnessed$
    SELECT inv.source_kind, inv.source_id, inv.side, inv.owner_id,
           inv.disposition IN ('RECONCILED', 'QUARANTINED_NO_EMAIL'),
           lr.provider_id, lr.provider_revision, lr.namespace_kind, lr.namespace_value, inv.witnessed_subject
      FROM public.auth_directory_inventory inv
      JOIN public.auth_directory_legacy_registrations lr
        ON lr.registration_id = inv.witnessed_issuer
     WHERE inv.inventory_generation = generation
       AND inv.side = 'system'
       AND inv.decision_outcome IS DISTINCT FROM 'source_removed'
       AND NOT public.auth_directory_placeholder_login(inv.witnessed_issuer, inv.witnessed_subject, inv.normalized_email)
       -- Same predicate as chk_auth_identity_bindings_subject.
       AND btrim(inv.witnessed_subject) <> ''
       AND char_length(inv.witnessed_subject) <= 512
    UNION ALL
    SELECT inv.source_kind, inv.source_id, inv.side, inv.owner_id,
           inv.disposition IN ('RECONCILED', 'QUARANTINED_NO_EMAIL'),
           p.id, p.revision, ns.namespace_kind, ns.namespace_value, inv.witnessed_subject
      FROM public.auth_directory_inventory inv
      JOIN public.auth_providers p
        ON p.protocol = 'oidc'
      JOIN public.auth_provider_namespaces ns
        ON ns.provider_id = p.id
       AND ns.provider_revision = p.revision
       AND ns.state = 'VERIFIED'
       AND ns.namespace_kind = 'oidc_issuer'
       AND ns.namespace_value = inv.witnessed_issuer
     WHERE inv.inventory_generation = generation
       AND inv.side = 'business'
       AND inv.decision_outcome IS DISTINCT FROM 'source_removed'
       -- Same predicate as chk_auth_identity_bindings_subject.
       AND btrim(inv.witnessed_subject) <> ''
       AND char_length(inv.witnessed_subject) <= 512
$witnessed$;

REVOKE ALL ON FUNCTION public.auth_directory_witnessed_credentials(BIGINT)
FROM PUBLIC, "${runtimeRole}";

-- ---------------------------------------------------------------------------
-- 12. One definition of "subject reserved by an unknown witness" (#1337 r16 W3 / C2T-1)
--
--     Called by the reconciliation script (step 2), Business V3, and the runtime claim
--     (`SharedLoginDirectoryRepository.isWitnessedCredentialUnbound`). Reads only
--     `public.auth_directory_inventory`, `public.auth_directory_legacy_registrations` and,
--     through section 6b, `public.auth_providers`, all of which `${runtimeRole}` already
--     holds SELECT on. A `bootstrap` or `local` witness that is not a placeholder (6b) is
--     an external witness like any other (#1337 r17 X3).
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.auth_directory_subject_reserved_by_unknown_witness(candidate_subject TEXT) RETURNS BOOLEAN
    LANGUAGE sql STABLE
    SET search_path = pg_catalog
AS $unknown_witness$
    SELECT candidate_subject IS NOT NULL
       AND btrim(candidate_subject) <> ''
       AND char_length(candidate_subject) <= 512
       AND EXISTS (
           SELECT 1
             FROM public.auth_directory_inventory inv
            WHERE inv.source_kind = 'system_user'
              AND (inv.disposition <> 'RECONCILED' OR inv.decision_outcome IS DISTINCT FROM 'source_removed')
              AND inv.witnessed_issuer IS NOT NULL
              AND NOT public.auth_directory_placeholder_login(inv.witnessed_issuer, inv.witnessed_subject, inv.normalized_email)
              AND inv.witnessed_subject = candidate_subject
              AND NOT EXISTS (
                  SELECT 1
                    FROM public.auth_directory_legacy_registrations lr
                   WHERE lr.registration_id = inv.witnessed_issuer
              )
       )
$unknown_witness$;

REVOKE ALL ON FUNCTION public.auth_directory_subject_reserved_by_unknown_witness(TEXT)
FROM PUBLIC, "${runtimeRole}";
GRANT EXECUTE ON FUNCTION public.auth_directory_subject_reserved_by_unknown_witness(TEXT)
TO "${runtimeRole}";

-- ---------------------------------------------------------------------------
-- 13. No provider is registered under a reserved name, from this commit on (#1337 r17 X3 rule 1, r18 D1)
--
--     `bootstrap`, `local`, `system` and `key` are `users.provider` values the system writes itself; every released
--     version refuses them in configuration. A row trigger, not a CHECK: it judges an INSERT and an UPDATE that sets
--     `registration_id`, for every login, the migration login included, and nothing else. A statement that leaves the
--     name alone (V79's trust backfill, any later migration's backfill) is not judged, so a row that already carries such
--     a name stays readable and migratable. Its freeze is the registry's (`SystemProviderPlans` refuses every command on
--     it with `invalid_registration_id`) and it signs nobody in (`OidcSuccessHandler`). The message names no subject,
--     address or provider.
-- ---------------------------------------------------------------------------

CREATE FUNCTION public.auth_providers_refuse_reserved_registration_id() RETURNS trigger
LANGUAGE plpgsql
SET search_path = pg_catalog
AS $reserved$
BEGIN
    IF NEW.registration_id IN ('bootstrap', 'local', 'system', 'key') THEN
        RAISE EXCEPTION 'registration_id is reserved'
            USING ERRCODE = 'check_violation',
                  SCHEMA = 'public', TABLE = 'auth_providers',
                  CONSTRAINT = 'chk_auth_providers_reserved_registration_id';
    END IF;
    RETURN NEW;
END
$reserved$;

REVOKE ALL ON FUNCTION public.auth_providers_refuse_reserved_registration_id() FROM PUBLIC, "${runtimeRole}";

CREATE TRIGGER trg_auth_providers_reserved_registration_id
    BEFORE INSERT OR UPDATE OF registration_id ON public.auth_providers
    FOR EACH ROW EXECUTE FUNCTION public.auth_providers_refuse_reserved_registration_id();
