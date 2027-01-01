-- =============================================================================
-- business_auth V7 — Business OAuth issuer: sign-in attempts, opening grants,
-- browser sessions, grants, keys and closure receipts (#1239, dp-auth-phase-2
-- A02a, metadata-db.md §4B)
--
-- Applied ONLY when datapipelines.business.enabled=true, by the verified
-- migration login, after public V79 and Business V6. The System issuer's own
-- rows are public V81; nothing here names one of its tables, and no Business
-- credential, key or receipt is shared with the System side.
--
-- Nothing is registered or signed here. Existing sessions stay administrative
-- rows: they gain no protocol marker, no evidence and no resource authority.
-- High-entropy values are stored as SHA-256 digests; the few that must be read
-- back (page context, upstream verifier, identity evidence) are sealed.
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
-- 1. Delegated backends: their own profile, never a confidential service client
-- ---------------------------------------------------------------------------

CREATE TABLE business_auth.oauth_delegation_clients (
    id                 UUID        NOT NULL,
    label              TEXT        NOT NULL,
    audience           TEXT        NOT NULL,
    owner_principal_id UUID        NOT NULL,
    owner_kind         TEXT        NOT NULL DEFAULT 'human',
    owner_epoch        BIGINT      NOT NULL,
    state              TEXT        NOT NULL DEFAULT 'ACTIVE',
    revision           BIGINT      NOT NULL DEFAULT 1,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    revoked_at         TIMESTAMPTZ NULL,

    CONSTRAINT pk_business_oauth_delegation_clients PRIMARY KEY (id),
    CONSTRAINT fk_business_oauth_delegation_clients_owner FOREIGN KEY (owner_principal_id, owner_kind)
        REFERENCES business_auth.principals (id, kind) ON DELETE RESTRICT,
    CONSTRAINT chk_business_oauth_delegation_clients_owner CHECK (owner_kind = 'human' AND owner_epoch >= 1),
    CONSTRAINT chk_business_oauth_delegation_clients_label CHECK (btrim(label) <> '' AND char_length(label) <= 256),
    CONSTRAINT chk_business_oauth_delegation_clients_audience CHECK (
        char_length(audience) <= 512 AND audience ~ '^https://[^\s#?*]+$'
    ),
    CONSTRAINT chk_business_oauth_delegation_clients_state CHECK (state IN ('ACTIVE', 'DISABLED', 'REVOKED')),
    CONSTRAINT chk_business_oauth_delegation_clients_revoked CHECK ((state = 'REVOKED') = (revoked_at IS NOT NULL)),
    CONSTRAINT chk_business_oauth_delegation_clients_revision CHECK (revision >= 1)
);

CREATE INDEX idx_business_oauth_delegation_clients_owner
    ON business_auth.oauth_delegation_clients (owner_principal_id, state);

CREATE TABLE business_auth.oauth_delegation_keys (
    id              UUID        NOT NULL,
    client_id       UUID        NOT NULL,
    kid             TEXT        NOT NULL,
    public_jwk_json JSONB       NOT NULL,
    state           TEXT        NOT NULL DEFAULT 'ACTIVE',
    valid_from      TIMESTAMPTZ NOT NULL,
    valid_until     TIMESTAMPTZ NOT NULL,
    retired_at      TIMESTAMPTZ NULL,
    revision        BIGINT      NOT NULL DEFAULT 1,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_business_oauth_delegation_keys PRIMARY KEY (id),
    CONSTRAINT uq_business_oauth_delegation_keys_kid UNIQUE (client_id, kid),
    CONSTRAINT fk_business_oauth_delegation_keys_client FOREIGN KEY (client_id)
        REFERENCES business_auth.oauth_delegation_clients (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_oauth_delegation_keys_kid CHECK (btrim(kid) <> '' AND char_length(kid) <= 128),
    CONSTRAINT chk_business_oauth_delegation_keys_jwk CHECK (
        jsonb_typeof(public_jwk_json) = 'object'
        AND public_jwk_json ->> 'kty' = 'RSA'
        AND public_jwk_json ->> 'kid' = kid
        AND public_jwk_json ? 'n' AND public_jwk_json ? 'e'
        AND NOT public_jwk_json ?| ARRAY['d', 'p', 'q', 'dp', 'dq', 'qi', 'oth', 'k', 'jku', 'x5u', 'x5c']
        AND octet_length(public_jwk_json::text) <= 4096
    ),
    CONSTRAINT chk_business_oauth_delegation_keys_state CHECK (state IN ('ACTIVE', 'RETIRED')),
    CONSTRAINT chk_business_oauth_delegation_keys_validity CHECK (valid_until > valid_from),
    CONSTRAINT chk_business_oauth_delegation_keys_retired CHECK ((state = 'RETIRED') = (retired_at IS NOT NULL)),
    CONSTRAINT chk_business_oauth_delegation_keys_revision CHECK (revision >= 1)
);

-- One permitted operation version of one backend, with the policy, scope and validity it was approved under.
CREATE TABLE business_auth.oauth_delegation_operations (
    id                UUID        NOT NULL,
    client_id         UUID        NOT NULL,
    audience          TEXT        NOT NULL,
    operation_id      TEXT        NOT NULL,
    operation_version INTEGER     NOT NULL,
    channel           TEXT        NOT NULL,
    action            TEXT        NOT NULL,
    resource_id       TEXT        NOT NULL,
    policy_id         TEXT        NOT NULL,
    policy_digest     BYTEA       NOT NULL,
    scope             TEXT        NOT NULL,
    tenant_id         UUID        NULL,
    state             TEXT        NOT NULL DEFAULT 'ACTIVE',
    revision          BIGINT      NOT NULL DEFAULT 1,
    valid_from        TIMESTAMPTZ NOT NULL,
    valid_until       TIMESTAMPTZ NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    ended_at          TIMESTAMPTZ NULL,

    CONSTRAINT pk_business_oauth_delegation_operations PRIMARY KEY (id),
    CONSTRAINT fk_business_oauth_delegation_operations_client FOREIGN KEY (client_id)
        REFERENCES business_auth.oauth_delegation_clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_delegation_operations_tenant FOREIGN KEY (tenant_id)
        REFERENCES business_auth.tenants (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_oauth_delegation_operations_text CHECK (
        char_length(audience) <= 512 AND audience ~ '^https://[^\s#?*]+$'
        AND btrim(operation_id) <> '' AND char_length(operation_id) <= 128
        AND btrim(channel) <> '' AND char_length(channel) <= 32
        AND btrim(action) <> '' AND char_length(action) <= 128
        AND btrim(resource_id) <> '' AND char_length(resource_id) <= 256
        AND btrim(policy_id) <> '' AND char_length(policy_id) <= 256
        AND octet_length(policy_digest) = 32
    ),
    CONSTRAINT chk_business_oauth_delegation_operations_scope CHECK (
        (scope = 'tenant' AND tenant_id IS NOT NULL) OR (scope = 'business' AND tenant_id IS NULL)
    ),
    CONSTRAINT chk_business_oauth_delegation_operations_state CHECK (state IN ('ACTIVE', 'ENDED')),
    CONSTRAINT chk_business_oauth_delegation_operations_ended CHECK ((state = 'ENDED') = (ended_at IS NOT NULL)),
    CONSTRAINT chk_business_oauth_delegation_operations_validity CHECK (valid_until IS NULL OR valid_until > valid_from),
    CONSTRAINT chk_business_oauth_delegation_operations_revisions CHECK (operation_version >= 1 AND revision >= 1)
);

CREATE UNIQUE INDEX uq_business_oauth_delegation_operations_live
    ON business_auth.oauth_delegation_operations (
        client_id, audience, operation_id, operation_version, channel, action, resource_id, scope, tenant_id)
    NULLS NOT DISTINCT WHERE state = 'ACTIVE';

CREATE INDEX idx_business_oauth_delegation_operations_tenant
    ON business_auth.oauth_delegation_operations (tenant_id) WHERE tenant_id IS NOT NULL;

-- ---------------------------------------------------------------------------
-- 2. Issuer signing keys
-- ---------------------------------------------------------------------------

CREATE TABLE business_auth.oauth_signing_keys (
    id                     UUID        NOT NULL,
    kid                    TEXT        NOT NULL,
    jwt_type               TEXT        NOT NULL,
    state                  TEXT        NOT NULL,
    revision               BIGINT      NOT NULL DEFAULT 1,
    public_jwk_json        JSONB       NOT NULL,
    private_key_sealed     BYTEA       NULL,
    encryption_key_version SMALLINT    NULL,
    authorization_epoch    BIGINT      NOT NULL,
    restore_epoch          BIGINT      NOT NULL,
    last_issued_expires_at TIMESTAMPTZ NULL,
    created_at             TIMESTAMPTZ NOT NULL,
    rotated_at             TIMESTAMPTZ NULL,
    retired_at             TIMESTAMPTZ NULL,
    retire_cause           TEXT        NULL,

    CONSTRAINT pk_business_oauth_signing_keys PRIMARY KEY (id),
    CONSTRAINT uq_business_oauth_signing_keys_kid UNIQUE (kid),
    CONSTRAINT chk_business_oauth_signing_keys_type CHECK (jwt_type = 'dp-business+jwt'),
    CONSTRAINT chk_business_oauth_signing_keys_kid CHECK (kid ~ '^business-[0-9a-f-]{36}$'),
    CONSTRAINT chk_business_oauth_signing_keys_state CHECK (state IN ('SIGNING', 'VERIFYING', 'RETIRED', 'QUARANTINED')),
    CONSTRAINT chk_business_oauth_signing_keys_public CHECK (
        jsonb_typeof(public_jwk_json) = 'object'
        AND public_jwk_json ->> 'kty' = 'RSA'
        AND public_jwk_json ->> 'kid' = kid
        AND NOT public_jwk_json ?| ARRAY['d', 'p', 'q', 'dp', 'dq', 'qi', 'oth', 'k']
    ),
    -- Only the current signer holds private material; every other state has erased it.
    CONSTRAINT chk_business_oauth_signing_keys_material CHECK (
        (state = 'SIGNING' AND private_key_sealed IS NOT NULL AND octet_length(private_key_sealed) > 0
            AND encryption_key_version IS NOT NULL AND encryption_key_version BETWEEN 1 AND 255)
        OR (state <> 'SIGNING' AND private_key_sealed IS NULL AND encryption_key_version IS NULL)
    ),
    CONSTRAINT chk_business_oauth_signing_keys_retired CHECK (
        (state IN ('RETIRED', 'QUARANTINED') AND retired_at IS NOT NULL
            AND retire_cause IN ('rotated', 'revoked', 'restored'))
        OR (state IN ('SIGNING', 'VERIFYING') AND retired_at IS NULL AND retire_cause IS NULL)
    ),
    CONSTRAINT chk_business_oauth_signing_keys_rotated CHECK (state <> 'VERIFYING' OR rotated_at IS NOT NULL),
    CONSTRAINT chk_business_oauth_signing_keys_revisions CHECK (
        revision >= 1 AND authorization_epoch >= 1 AND restore_epoch >= 1
    )
);

CREATE UNIQUE INDEX uq_business_oauth_signing_keys_one_signing
    ON business_auth.oauth_signing_keys (jwt_type)
    WHERE state = 'SIGNING';

-- ---------------------------------------------------------------------------
-- 3. Sign-in attempts and sealed sign-in evidence
-- ---------------------------------------------------------------------------

-- One authorization request. The client's own state is kept apart from the state, nonce and verifier this server
-- generated for the provider, and both are bound to the browser that started the attempt. An attempt that adds an identity
-- to a signed-in person also names the intent and the session it was started for; it leads to no code, so it has no
-- challenge of a client. What the callback verified is sealed here until one proof takes it over.
CREATE TABLE business_auth.oauth_attempts (
    id                        UUID        NOT NULL,
    purpose                   TEXT        NOT NULL DEFAULT 'sign_in',
    link_intent_id            UUID        NULL,
    link_principal_id         UUID        NULL,
    link_session_id           UUID        NULL,
    link_session_revision     BIGINT      NULL,
    browser_digest            BYTEA       NOT NULL,
    upstream_state_digest     BYTEA       NOT NULL,
    client_id                 UUID        NOT NULL,
    client_revision           BIGINT      NOT NULL,
    resource                  TEXT        NOT NULL,
    redirect_uri              TEXT        NOT NULL,
    origin                    TEXT        NULL,
    state_sealed              BYTEA       NOT NULL,
    upstream_sealed           BYTEA       NOT NULL,
    encryption_key_version    SMALLINT    NOT NULL,
    code_challenge            TEXT        NULL,
    provider_id               UUID        NOT NULL,
    provider_revision         BIGINT      NOT NULL,
    provider_binding_id       UUID        NOT NULL,
    provider_binding_revision BIGINT      NOT NULL,
    entry_id                  UUID        NOT NULL,
    entry_revision            BIGINT      NOT NULL,
    pins_json                 JSONB       NOT NULL,
    authorization_epoch       BIGINT      NOT NULL,
    restore_epoch             BIGINT      NOT NULL,
    verified_sealed           BYTEA       NULL,
    verified_key_version      SMALLINT    NULL,
    state                     TEXT        NOT NULL DEFAULT 'PENDING',
    revision                  BIGINT      NOT NULL DEFAULT 1,
    created_at                TIMESTAMPTZ NOT NULL,
    expires_at                TIMESTAMPTZ NOT NULL,
    consumed_at               TIMESTAMPTZ NULL,

    CONSTRAINT pk_business_oauth_attempts PRIMARY KEY (id),
    CONSTRAINT uq_business_oauth_attempts_browser UNIQUE (browser_digest),
    CONSTRAINT uq_business_oauth_attempts_upstream UNIQUE (upstream_state_digest),
    CONSTRAINT fk_business_oauth_attempts_client FOREIGN KEY (client_id)
        REFERENCES business_auth.clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_attempts_provider FOREIGN KEY (provider_id)
        REFERENCES public.auth_providers (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_attempts_binding FOREIGN KEY (provider_binding_id)
        REFERENCES business_auth.provider_bindings (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_attempts_entry FOREIGN KEY (entry_id)
        REFERENCES business_auth.client_entries (entry_id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_attempts_link_session FOREIGN KEY (link_session_id)
        REFERENCES business_auth.sessions (sid) ON DELETE RESTRICT,
    CONSTRAINT chk_business_oauth_attempts_purpose CHECK (purpose IN ('sign_in', 'identity_link')),
    -- A CHECK that evaluates to NULL accepts its row, so a nullable column is tested for NULL before it is compared.
    CONSTRAINT chk_business_oauth_attempts_link CHECK (
        (purpose = 'identity_link'
            AND num_nonnulls(link_intent_id, link_principal_id, link_session_id, link_session_revision) = 4)
        OR (purpose = 'sign_in'
            AND num_nulls(link_intent_id, link_principal_id, link_session_id, link_session_revision) = 4)
    ),
    CONSTRAINT chk_business_oauth_attempts_challenge CHECK (
        (purpose = 'sign_in' AND code_challenge IS NOT NULL AND code_challenge ~ '^[A-Za-z0-9_-]{43}$')
        OR (purpose = 'identity_link' AND code_challenge IS NULL)
    ),
    CONSTRAINT chk_business_oauth_attempts_verified CHECK (
        (verified_sealed IS NULL AND verified_key_version IS NULL)
        OR (verified_sealed IS NOT NULL AND verified_key_version IS NOT NULL AND state = 'CONSUMED'
            AND octet_length(verified_sealed) BETWEEN 1 AND 8192 AND verified_key_version BETWEEN 1 AND 255)
    ),
    CONSTRAINT chk_business_oauth_attempts_digests CHECK (
        octet_length(browser_digest) = 32 AND octet_length(upstream_state_digest) = 32
    ),
    CONSTRAINT chk_business_oauth_attempts_request CHECK (
        char_length(resource) <= 512 AND char_length(redirect_uri) <= 1024 AND redirect_uri ~ '^https://[^\s#*]+$'
        AND (origin IS NULL OR char_length(origin) <= 512)
        AND octet_length(state_sealed) BETWEEN 1 AND 2048
        AND octet_length(upstream_sealed) BETWEEN 1 AND 2048
        AND encryption_key_version BETWEEN 1 AND 255
    ),
    CONSTRAINT chk_business_oauth_attempts_pins CHECK (
        jsonb_typeof(pins_json) = 'object' AND octet_length(pins_json::text) <= 16384
    ),
    CONSTRAINT chk_business_oauth_attempts_state CHECK (
        (state = 'PENDING' AND consumed_at IS NULL)
        OR (state IN ('CONSUMED', 'REFUSED') AND consumed_at IS NOT NULL)
    ),
    CONSTRAINT chk_business_oauth_attempts_revisions CHECK (
        client_revision >= 1 AND provider_revision >= 1 AND provider_binding_revision >= 1 AND entry_revision >= 1
        AND authorization_epoch >= 1 AND restore_epoch >= 1 AND revision >= 1
        AND (link_session_revision IS NULL OR link_session_revision >= 1)
    ),
    CONSTRAINT chk_business_oauth_attempts_expiry CHECK (
        expires_at > created_at AND expires_at <= created_at + INTERVAL '15 minutes'
    )
);

CREATE INDEX idx_business_oauth_attempts_expiry ON business_auth.oauth_attempts (expires_at, id);
-- One provider transaction per link intent, on whichever server it was started.
CREATE UNIQUE INDEX uq_business_oauth_attempts_link_intent
    ON business_auth.oauth_attempts (link_intent_id)
    WHERE link_intent_id IS NOT NULL;
CREATE INDEX idx_business_oauth_attempts_link_session
    ON business_auth.oauth_attempts (link_session_id)
    WHERE link_session_id IS NOT NULL;
CREATE INDEX idx_business_oauth_attempts_client ON business_auth.oauth_attempts (client_id, state);
CREATE INDEX idx_business_oauth_attempts_provider ON business_auth.oauth_attempts (provider_id, state);

-- One purpose per proof. Only the holder of the opaque value can name the row; the identity evidence stays sealed, and it is
-- gone as soon as the proof is used, closed or found expired.
CREATE TABLE business_auth.oauth_sign_in_proofs (
    id                     UUID        NOT NULL,
    purpose                TEXT        NOT NULL,
    proof_digest           BYTEA       NOT NULL,
    client_id              UUID        NOT NULL,
    origin                 TEXT        NOT NULL,
    browser_digest         BYTEA       NOT NULL,
    provider_id            UUID        NOT NULL,
    provider_revision      BIGINT      NOT NULL,
    attempt_id             UUID        NOT NULL,
    principal_id           UUID        NULL,
    identity_link_id       UUID        NULL,
    intent_id              UUID        NULL,
    session_id             UUID        NULL,
    session_revision       BIGINT      NULL,
    transition_id          UUID        NULL,
    evidence_sealed        BYTEA       NULL,
    encryption_key_version SMALLINT    NOT NULL,
    authorization_epoch    BIGINT      NOT NULL,
    restore_epoch          BIGINT      NOT NULL,
    state                  TEXT        NOT NULL DEFAULT 'ISSUED',
    created_at             TIMESTAMPTZ NOT NULL,
    expires_at             TIMESTAMPTZ NOT NULL,
    consumed_at            TIMESTAMPTZ NULL,

    CONSTRAINT pk_business_oauth_sign_in_proofs PRIMARY KEY (id),
    CONSTRAINT uq_business_oauth_sign_in_proofs_digest UNIQUE (proof_digest),
    CONSTRAINT fk_business_oauth_sign_in_proofs_client FOREIGN KEY (client_id)
        REFERENCES business_auth.clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_sign_in_proofs_provider FOREIGN KEY (provider_id)
        REFERENCES public.auth_providers (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_sign_in_proofs_principal FOREIGN KEY (principal_id)
        REFERENCES business_auth.principals (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_sign_in_proofs_link FOREIGN KEY (identity_link_id)
        REFERENCES business_auth.identity_links (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_sign_in_proofs_session FOREIGN KEY (session_id)
        REFERENCES business_auth.sessions (sid) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_sign_in_proofs_transition FOREIGN KEY (transition_id)
        REFERENCES public.write_transitions (transition_id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_oauth_sign_in_proofs_purpose CHECK (
        (purpose = 'managed_onboarding'
            AND intent_id IS NULL AND session_id IS NULL AND session_revision IS NULL AND transition_id IS NULL)
        OR (purpose = 'identity_link'
            AND intent_id IS NOT NULL AND session_id IS NOT NULL AND session_revision IS NOT NULL
            AND principal_id IS NOT NULL AND transition_id IS NULL)
        OR (purpose = 'transition_status'
            AND transition_id IS NOT NULL AND principal_id IS NOT NULL AND identity_link_id IS NOT NULL
            AND intent_id IS NULL AND session_id IS NULL AND session_revision IS NULL)
    ),
    CONSTRAINT chk_business_oauth_sign_in_proofs_digests CHECK (
        octet_length(proof_digest) = 32 AND octet_length(browser_digest) = 32
        AND (evidence_sealed IS NULL OR octet_length(evidence_sealed) BETWEEN 1 AND 8192)
        AND encryption_key_version BETWEEN 1 AND 255
        AND btrim(origin) <> '' AND char_length(origin) <= 512
    ),
    -- A status proof is read-only and repeatable until it expires; the other two are used once.
    CONSTRAINT chk_business_oauth_sign_in_proofs_state CHECK (
        (state = 'ISSUED' AND consumed_at IS NULL)
        OR (state = 'CONSUMED' AND consumed_at IS NOT NULL AND purpose <> 'transition_status')
        OR (state = 'CLOSED' AND consumed_at IS NOT NULL)
    ),
    CONSTRAINT chk_business_oauth_sign_in_proofs_evidence CHECK ((state = 'ISSUED') = (evidence_sealed IS NOT NULL)),
    CONSTRAINT chk_business_oauth_sign_in_proofs_revisions CHECK (
        provider_revision >= 1 AND (session_revision IS NULL OR session_revision >= 1)
        AND authorization_epoch >= 1 AND restore_epoch >= 1
    ),
    CONSTRAINT chk_business_oauth_sign_in_proofs_expiry CHECK (
        expires_at > created_at AND expires_at <= created_at + INTERVAL '5 minutes'
    )
);

CREATE INDEX idx_business_oauth_sign_in_proofs_expiry ON business_auth.oauth_sign_in_proofs (expires_at, id);
-- A completed link sign-in, and the intent it was for, give one proof.
CREATE UNIQUE INDEX uq_business_oauth_sign_in_proofs_link_attempt
    ON business_auth.oauth_sign_in_proofs (attempt_id)
    WHERE purpose = 'identity_link';
CREATE UNIQUE INDEX uq_business_oauth_sign_in_proofs_intent
    ON business_auth.oauth_sign_in_proofs (intent_id)
    WHERE intent_id IS NOT NULL;
CREATE INDEX idx_business_oauth_sign_in_proofs_principal
    ON business_auth.oauth_sign_in_proofs (principal_id, state) WHERE principal_id IS NOT NULL;
CREATE INDEX idx_business_oauth_sign_in_proofs_transition
    ON business_auth.oauth_sign_in_proofs (transition_id) WHERE transition_id IS NOT NULL;

-- ---------------------------------------------------------------------------
-- 4. Protocol sessions
-- ---------------------------------------------------------------------------

ALTER TABLE business_auth.sessions
    ALTER COLUMN subject_principal_id DROP NOT NULL,
    DROP CONSTRAINT chk_business_sessions_state,
    ADD COLUMN protocol          BOOLEAN     NOT NULL DEFAULT FALSE,
    ADD COLUMN origin            TEXT        NULL,
    ADD COLUMN entry_id          UUID        NULL,
    ADD COLUMN identity_link_id  UUID        NULL,
    ADD COLUMN evidence_proof_id UUID        NULL,
    ADD COLUMN pins_json         JSONB       NULL,
    ADD COLUMN last_activity_at  TIMESTAMPTZ NULL,
    ADD COLUMN ended_at          TIMESTAMPTZ NULL,
    ADD COLUMN locator_digest    BYTEA       NULL;

ALTER TABLE business_auth.sessions
    ADD CONSTRAINT uq_business_sessions_locator UNIQUE (locator_digest),
    ADD CONSTRAINT fk_business_sessions_entry FOREIGN KEY (entry_id)
        REFERENCES business_auth.client_entries (entry_id) ON DELETE RESTRICT,
    ADD CONSTRAINT fk_business_sessions_link FOREIGN KEY (identity_link_id)
        REFERENCES business_auth.identity_links (id) ON DELETE RESTRICT,
    ADD CONSTRAINT fk_business_sessions_evidence FOREIGN KEY (evidence_proof_id)
        REFERENCES business_auth.oauth_sign_in_proofs (id) ON DELETE RESTRICT,
    ADD CONSTRAINT chk_business_sessions_state CHECK (
        (NOT protocol AND state IN ('ACTIVE', 'PENDING_TRANSITION', 'REVOKED', 'EXPIRED'))
        OR (protocol AND state IN (
            'UNBOUND', 'NO_ACCESS', 'CHOOSING', 'ACTIVE', 'ACTING', 'PENDING_TRANSITION', 'ENDED', 'EXPIRED', 'REVOKED'))
    ),
    -- An administrative row keeps every earlier rule and carries no protocol evidence.
    ADD CONSTRAINT chk_business_sessions_protocol CHECK (
        (NOT protocol AND subject_principal_id IS NOT NULL AND origin IS NULL AND entry_id IS NULL
            AND identity_link_id IS NULL AND evidence_proof_id IS NULL AND pins_json IS NULL
            AND last_activity_at IS NULL AND ended_at IS NULL AND locator_digest IS NULL)
        OR (protocol AND entry_id IS NOT NULL AND pins_json IS NOT NULL AND jsonb_typeof(pins_json) = 'object'
            AND octet_length(pins_json::text) <= 65536 AND last_activity_at IS NOT NULL
            AND (origin IS NULL) = (locator_digest IS NULL)
            AND (locator_digest IS NULL OR octet_length(locator_digest) = 32)
            AND (state IN ('ENDED', 'EXPIRED', 'REVOKED')) = (ended_at IS NOT NULL)
            AND expires_at <= created_at + INTERVAL '8 hours')
    ),
    -- Only an unbound protocol session, or what it was closed into, has no subject.
    ADD CONSTRAINT chk_business_sessions_shape CHECK (
        NOT protocol
        OR (state = 'UNBOUND' AND subject_principal_id IS NULL AND identity_link_id IS NULL
            AND actor_principal_id IS NULL AND selected_assignment_id IS NULL AND evidence_proof_id IS NOT NULL)
        OR (state IN ('NO_ACCESS', 'CHOOSING') AND subject_principal_id IS NOT NULL AND identity_link_id IS NOT NULL
            AND actor_principal_id IS NULL AND selected_assignment_id IS NULL)
        OR (state = 'ACTIVE' AND subject_principal_id IS NOT NULL AND identity_link_id IS NOT NULL
            AND actor_principal_id IS NULL AND selected_assignment_id IS NOT NULL)
        OR (state = 'ACTING' AND subject_principal_id IS NOT NULL AND identity_link_id IS NOT NULL
            AND actor_principal_id IS NOT NULL AND selected_assignment_id IS NOT NULL)
        OR (state = 'PENDING_TRANSITION' AND subject_principal_id IS NOT NULL AND identity_link_id IS NOT NULL)
        OR (state IN ('ENDED', 'EXPIRED', 'REVOKED')
            AND (subject_principal_id IS NOT NULL
                OR (evidence_proof_id IS NOT NULL AND actor_principal_id IS NULL AND selected_assignment_id IS NULL)))
    );

CREATE INDEX idx_business_sessions_evidence
    ON business_auth.sessions (evidence_proof_id) WHERE evidence_proof_id IS NOT NULL;
CREATE INDEX idx_business_sessions_entry
    ON business_auth.sessions (entry_id, state) WHERE entry_id IS NOT NULL;

-- ---------------------------------------------------------------------------
-- 5. Families, codes, opening grants, bearers, page proofs and grants
-- ---------------------------------------------------------------------------

CREATE TABLE business_auth.oauth_families (
    id                     UUID        NOT NULL,
    kind                   TEXT        NOT NULL,
    client_id              UUID        NOT NULL,
    subject_principal_id   UUID        NULL,
    session_id             UUID        NULL,
    authorization_id       UUID        NULL,
    authorization_revision BIGINT      NULL,
    delegation_client_id   UUID        NULL,
    delegation_key_id      UUID        NULL,
    operation_grant_id     UUID        NULL,
    -- Consent families only: the current generation and the subject token it pins (null before the first issue).
    generation             BIGINT      NOT NULL DEFAULT 0,
    subject_token_id       UUID        NULL,
    state                  TEXT        NOT NULL DEFAULT 'OPEN',
    revision               BIGINT      NOT NULL DEFAULT 1,
    created_at             TIMESTAMPTZ NOT NULL,
    expires_at             TIMESTAMPTZ NOT NULL,
    closed_at              TIMESTAMPTZ NULL,
    close_cause            TEXT        NULL,

    CONSTRAINT pk_business_oauth_families PRIMARY KEY (id),
    CONSTRAINT uq_business_oauth_families_authorization UNIQUE (authorization_id),
    CONSTRAINT fk_business_oauth_families_client FOREIGN KEY (client_id)
        REFERENCES business_auth.clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_families_subject FOREIGN KEY (subject_principal_id)
        REFERENCES business_auth.principals (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_families_session FOREIGN KEY (session_id)
        REFERENCES business_auth.sessions (sid) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_families_delegation FOREIGN KEY (delegation_client_id)
        REFERENCES business_auth.oauth_delegation_clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_families_delegation_key FOREIGN KEY (delegation_key_id)
        REFERENCES business_auth.oauth_delegation_keys (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_families_operation FOREIGN KEY (operation_grant_id)
        REFERENCES business_auth.oauth_delegation_operations (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_oauth_families_kind CHECK (
        (kind IN ('code_child', 'service')
            AND authorization_id IS NULL AND authorization_revision IS NULL
            AND delegation_client_id IS NULL AND delegation_key_id IS NULL AND operation_grant_id IS NULL
            AND generation = 0 AND subject_token_id IS NULL
            AND (kind = 'code_child' OR (subject_principal_id IS NOT NULL AND session_id IS NULL)))
        OR (kind = 'consent' AND subject_principal_id IS NOT NULL AND session_id IS NOT NULL
            AND authorization_id IS NOT NULL AND authorization_revision IS NOT NULL
            AND delegation_client_id IS NOT NULL AND delegation_key_id IS NOT NULL AND operation_grant_id IS NOT NULL
            AND generation >= 0 AND (generation = 0) = (subject_token_id IS NULL))
    ),
    CONSTRAINT chk_business_oauth_families_state CHECK (state IN ('OPEN', 'CLOSED')),
    CONSTRAINT chk_business_oauth_families_closed CHECK (
        (state = 'OPEN' AND closed_at IS NULL AND close_cause IS NULL)
        OR (state = 'CLOSED' AND closed_at IS NOT NULL AND close_cause IN (
            'token_revoked', 'code_replayed', 'member_withdrawal', 'session_closed', 'expired'))
    ),
    CONSTRAINT chk_business_oauth_families_revisions CHECK (
        revision >= 1 AND (authorization_revision IS NULL OR authorization_revision >= 1)
    ),
    CONSTRAINT chk_business_oauth_families_expiry CHECK (expires_at > created_at)
);

CREATE INDEX idx_business_oauth_families_client ON business_auth.oauth_families (client_id, state);
CREATE INDEX idx_business_oauth_families_subject
    ON business_auth.oauth_families (subject_principal_id, state) WHERE subject_principal_id IS NOT NULL;
CREATE INDEX idx_business_oauth_families_session
    ON business_auth.oauth_families (session_id, state) WHERE session_id IS NOT NULL;
CREATE INDEX idx_business_oauth_families_delegation
    ON business_auth.oauth_families (delegation_client_id, state) WHERE delegation_client_id IS NOT NULL;

CREATE TABLE business_auth.oauth_codes (
    id                        UUID        NOT NULL,
    code_digest               BYTEA       NOT NULL,
    attempt_id                UUID        NULL,
    browser_digest            BYTEA       NOT NULL,
    client_id                 UUID        NOT NULL,
    client_revision           BIGINT      NOT NULL,
    resource                  TEXT        NOT NULL,
    redirect_uri              TEXT        NOT NULL,
    origin                    TEXT        NULL,
    code_challenge            TEXT        NOT NULL,
    provider_id               UUID        NOT NULL,
    provider_revision         BIGINT      NOT NULL,
    provider_binding_id       UUID        NOT NULL,
    provider_binding_revision BIGINT      NOT NULL,
    entry_id                  UUID        NOT NULL,
    entry_revision            BIGINT      NOT NULL,
    principal_id              UUID        NULL,
    identity_link_id          UUID        NULL,
    identity_link_revision    BIGINT      NULL,
    evidence_proof_id         UUID        NULL,
    pins_json                 JSONB       NOT NULL,
    authorization_epoch       BIGINT      NOT NULL,
    restore_epoch             BIGINT      NOT NULL,
    state                     TEXT        NOT NULL DEFAULT 'ISSUED',
    minted_family_id          UUID        NULL,
    revision                  BIGINT      NOT NULL DEFAULT 1,
    created_at                TIMESTAMPTZ NOT NULL,
    expires_at                TIMESTAMPTZ NOT NULL,
    consumed_at               TIMESTAMPTZ NULL,

    CONSTRAINT pk_business_oauth_codes PRIMARY KEY (id),
    CONSTRAINT uq_business_oauth_codes_digest UNIQUE (code_digest),
    CONSTRAINT uq_business_oauth_codes_minted_family UNIQUE (minted_family_id),
    CONSTRAINT fk_business_oauth_codes_attempt FOREIGN KEY (attempt_id)
        REFERENCES business_auth.oauth_attempts (id) ON DELETE SET NULL,
    CONSTRAINT fk_business_oauth_codes_client FOREIGN KEY (client_id)
        REFERENCES business_auth.clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_codes_provider FOREIGN KEY (provider_id)
        REFERENCES public.auth_providers (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_codes_binding FOREIGN KEY (provider_binding_id)
        REFERENCES business_auth.provider_bindings (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_codes_entry FOREIGN KEY (entry_id)
        REFERENCES business_auth.client_entries (entry_id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_codes_principal FOREIGN KEY (principal_id)
        REFERENCES business_auth.principals (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_codes_link FOREIGN KEY (identity_link_id)
        REFERENCES business_auth.identity_links (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_codes_evidence FOREIGN KEY (evidence_proof_id)
        REFERENCES business_auth.oauth_sign_in_proofs (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_codes_minted_family FOREIGN KEY (minted_family_id)
        REFERENCES business_auth.oauth_families (id) ON DELETE RESTRICT,
    -- A code is either for the person behind one verified link, or for a verified identity that has no link yet and may
    -- only reach a registered onboarding.
    CONSTRAINT chk_business_oauth_codes_person CHECK (
        (principal_id IS NOT NULL AND identity_link_id IS NOT NULL AND identity_link_revision IS NOT NULL
            AND evidence_proof_id IS NULL)
        OR (principal_id IS NULL AND identity_link_id IS NULL AND identity_link_revision IS NULL
            AND evidence_proof_id IS NOT NULL AND origin IS NOT NULL)
    ),
    CONSTRAINT chk_business_oauth_codes_digest CHECK (
        octet_length(code_digest) = 32 AND octet_length(browser_digest) = 32
    ),
    CONSTRAINT chk_business_oauth_codes_request CHECK (
        char_length(resource) <= 512 AND char_length(redirect_uri) <= 1024 AND redirect_uri ~ '^https://[^\s#*]+$'
        AND (origin IS NULL OR char_length(origin) <= 512) AND code_challenge ~ '^[A-Za-z0-9_-]{43}$'
    ),
    CONSTRAINT chk_business_oauth_codes_pins CHECK (
        jsonb_typeof(pins_json) = 'object' AND octet_length(pins_json::text) <= 65536
    ),
    CONSTRAINT chk_business_oauth_codes_state CHECK (
        (state = 'ISSUED' AND consumed_at IS NULL AND minted_family_id IS NULL)
        OR (state = 'CONSUMED' AND consumed_at IS NOT NULL AND minted_family_id IS NOT NULL)
        OR (state = 'CLOSED' AND consumed_at IS NOT NULL AND minted_family_id IS NULL)
    ),
    CONSTRAINT chk_business_oauth_codes_revisions CHECK (
        client_revision >= 1 AND provider_revision >= 1 AND provider_binding_revision >= 1 AND entry_revision >= 1
        AND identity_link_revision >= 1 AND authorization_epoch >= 1 AND restore_epoch >= 1 AND revision >= 1
    ),
    CONSTRAINT chk_business_oauth_codes_expiry CHECK (
        expires_at > created_at AND expires_at <= created_at + INTERVAL '10 minutes'
    )
);

CREATE INDEX idx_business_oauth_codes_expiry ON business_auth.oauth_codes (expires_at, id);
CREATE INDEX idx_business_oauth_codes_client ON business_auth.oauth_codes (client_id, state);
CREATE INDEX idx_business_oauth_codes_principal ON business_auth.oauth_codes (principal_id, state);
CREATE INDEX idx_business_oauth_codes_evidence
    ON business_auth.oauth_codes (evidence_proof_id) WHERE evidence_proof_id IS NOT NULL;
CREATE INDEX idx_business_oauth_codes_attempt
    ON business_auth.oauth_codes (attempt_id) WHERE attempt_id IS NOT NULL;

-- The 60-second bearer a browser exchanges for its session, once.
CREATE TABLE business_auth.opening_grants (
    id             UUID        NOT NULL,
    grant_digest   BYTEA       NOT NULL,
    code_id        UUID        NOT NULL,
    family_id      UUID        NOT NULL,
    browser_digest BYTEA       NOT NULL,
    client_id      UUID        NOT NULL,
    origin         TEXT        NOT NULL,
    audience       TEXT        NOT NULL,
    principal_id   UUID        NULL,
    restore_epoch  BIGINT      NOT NULL,
    state          TEXT        NOT NULL DEFAULT 'ISSUED',
    session_id     UUID        NULL,
    created_at     TIMESTAMPTZ NOT NULL,
    expires_at     TIMESTAMPTZ NOT NULL,
    consumed_at    TIMESTAMPTZ NULL,

    CONSTRAINT pk_business_opening_grants PRIMARY KEY (id),
    CONSTRAINT uq_business_opening_grants_digest UNIQUE (grant_digest),
    CONSTRAINT uq_business_opening_grants_code UNIQUE (code_id),
    CONSTRAINT uq_business_opening_grants_session UNIQUE (session_id),
    CONSTRAINT fk_business_opening_grants_code FOREIGN KEY (code_id)
        REFERENCES business_auth.oauth_codes (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_opening_grants_family FOREIGN KEY (family_id)
        REFERENCES business_auth.oauth_families (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_opening_grants_client FOREIGN KEY (client_id)
        REFERENCES business_auth.clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_opening_grants_principal FOREIGN KEY (principal_id)
        REFERENCES business_auth.principals (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_opening_grants_session FOREIGN KEY (session_id)
        REFERENCES business_auth.sessions (sid) ON DELETE RESTRICT,
    CONSTRAINT chk_business_opening_grants_digests CHECK (
        octet_length(grant_digest) = 32 AND octet_length(browser_digest) = 32
    ),
    CONSTRAINT chk_business_opening_grants_target CHECK (
        btrim(origin) <> '' AND char_length(origin) <= 512 AND btrim(audience) <> '' AND char_length(audience) <= 512
        AND restore_epoch >= 1
    ),
    CONSTRAINT chk_business_opening_grants_state CHECK (
        (state = 'ISSUED' AND consumed_at IS NULL AND session_id IS NULL)
        OR (state = 'CONSUMED' AND consumed_at IS NOT NULL)
        OR (state = 'CLOSED' AND consumed_at IS NOT NULL AND session_id IS NULL)
    ),
    CONSTRAINT chk_business_opening_grants_expiry CHECK (
        expires_at > created_at AND expires_at <= created_at + INTERVAL '60 seconds'
    )
);

CREATE INDEX idx_business_opening_grants_expiry ON business_auth.opening_grants (expires_at, id);
CREATE INDEX idx_business_opening_grants_client ON business_auth.opening_grants (client_id, state);
CREATE INDEX idx_business_opening_grants_principal ON business_auth.opening_grants (principal_id, state);
CREATE INDEX idx_business_opening_grants_family ON business_auth.opening_grants (family_id);

CREATE TABLE business_auth.session_bearers (
    id               UUID        NOT NULL,
    session_id       UUID        NOT NULL,
    client_id        UUID        NOT NULL,
    bearer_digest    BYTEA       NOT NULL,
    session_revision BIGINT      NOT NULL,
    context_revision BIGINT      NOT NULL,
    restore_epoch    BIGINT      NOT NULL,
    state            TEXT        NOT NULL DEFAULT 'LIVE',
    created_at       TIMESTAMPTZ NOT NULL,
    expires_at       TIMESTAMPTZ NOT NULL,
    closed_at        TIMESTAMPTZ NULL,

    CONSTRAINT pk_business_session_bearers PRIMARY KEY (id),
    CONSTRAINT uq_business_session_bearers_digest UNIQUE (bearer_digest),
    CONSTRAINT fk_business_session_bearers_session FOREIGN KEY (session_id)
        REFERENCES business_auth.sessions (sid) ON DELETE RESTRICT,
    CONSTRAINT fk_business_session_bearers_client FOREIGN KEY (client_id)
        REFERENCES business_auth.clients (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_session_bearers_digest CHECK (octet_length(bearer_digest) = 32),
    CONSTRAINT chk_business_session_bearers_state CHECK (
        (state = 'LIVE' AND closed_at IS NULL) OR (state = 'CLOSED' AND closed_at IS NOT NULL)
    ),
    CONSTRAINT chk_business_session_bearers_revisions CHECK (
        session_revision >= 1 AND context_revision >= 1 AND restore_epoch >= 1
    ),
    CONSTRAINT chk_business_session_bearers_expiry CHECK (
        expires_at > created_at AND expires_at <= created_at + INTERVAL '15 minutes'
    )
);

CREATE INDEX idx_business_session_bearers_session
    ON business_auth.session_bearers (session_id, state, created_at, id);
CREATE INDEX idx_business_session_bearers_client ON business_auth.session_bearers (client_id);
CREATE INDEX idx_business_session_bearers_expiry ON business_auth.session_bearers (expires_at, id);

-- The current page context: 32 random bytes, looked up by digest and sealed so a shared page can render them again.
CREATE TABLE business_auth.page_proofs (
    id                     UUID        NOT NULL,
    session_id             UUID        NOT NULL,
    client_id              UUID        NOT NULL,
    context_revision       BIGINT      NOT NULL,
    proof_digest           BYTEA       NOT NULL,
    proof_sealed           BYTEA       NOT NULL,
    encryption_key_version SMALLINT    NOT NULL,
    state                  TEXT        NOT NULL DEFAULT 'LIVE',
    created_at             TIMESTAMPTZ NOT NULL,
    closed_at              TIMESTAMPTZ NULL,

    CONSTRAINT pk_business_page_proofs PRIMARY KEY (id),
    CONSTRAINT uq_business_page_proofs_digest UNIQUE (proof_digest),
    CONSTRAINT uq_business_page_proofs_context UNIQUE (session_id, context_revision),
    CONSTRAINT fk_business_page_proofs_session FOREIGN KEY (session_id)
        REFERENCES business_auth.sessions (sid) ON DELETE RESTRICT,
    CONSTRAINT fk_business_page_proofs_client FOREIGN KEY (client_id)
        REFERENCES business_auth.clients (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_page_proofs_material CHECK (
        octet_length(proof_digest) = 32 AND octet_length(proof_sealed) BETWEEN 1 AND 512
        AND encryption_key_version BETWEEN 1 AND 255
    ),
    CONSTRAINT chk_business_page_proofs_state CHECK (
        (state = 'LIVE' AND closed_at IS NULL) OR (state = 'CLOSED' AND closed_at IS NOT NULL)
    ),
    CONSTRAINT chk_business_page_proofs_revision CHECK (context_revision >= 1)
);

CREATE UNIQUE INDEX uq_business_page_proofs_live
    ON business_auth.page_proofs (session_id) WHERE state = 'LIVE';
CREATE INDEX idx_business_page_proofs_client ON business_auth.page_proofs (client_id);

-- The primary lineage of every issued Business token, keyed by its jti.
CREATE TABLE business_auth.oauth_grants (
    id                     UUID        NOT NULL,
    grant_type             TEXT        NOT NULL,
    family_id              UUID        NOT NULL,
    code_id                UUID        NULL,
    parent_grant_id        UUID        NULL,
    client_id              UUID        NOT NULL,
    client_revision        BIGINT      NOT NULL,
    delegation_client_id   UUID        NULL,
    delegation_owner_epoch BIGINT      NULL,
    operation_grant_id     UUID        NULL,
    subject_principal_id   UUID        NOT NULL,
    principal_type         TEXT        NOT NULL,
    actor_principal_id     UUID        NULL,
    actor_kind             TEXT        NULL,
    audience               TEXT        NOT NULL,
    scope                  TEXT        NOT NULL,
    tenant_id              UUID        NULL,
    role_code              TEXT        NOT NULL,
    assignment_id          UUID        NOT NULL,
    assignment_revision    BIGINT      NOT NULL,
    session_id             UUID        NULL,
    session_revision       BIGINT      NULL,
    context_revision       BIGINT      NULL,
    entry_id               UUID        NULL,
    provider_binding_id    UUID        NULL,
    identity_link_id       UUID        NULL,
    client_kid             TEXT        NULL,
    signing_key_id         UUID        NOT NULL,
    generation             BIGINT      NULL,
    pins_json              JSONB       NOT NULL,
    authorization_epoch    BIGINT      NOT NULL,
    restore_epoch          BIGINT      NOT NULL,
    state                  TEXT        NOT NULL DEFAULT 'ACTIVE',
    revision               BIGINT      NOT NULL DEFAULT 1,
    issued_at              TIMESTAMPTZ NOT NULL,
    expires_at             TIMESTAMPTZ NOT NULL,
    revoked_at             TIMESTAMPTZ NULL,

    CONSTRAINT pk_business_oauth_grants PRIMARY KEY (id),
    CONSTRAINT uq_business_oauth_grants_code UNIQUE (code_id),
    CONSTRAINT fk_business_oauth_grants_family FOREIGN KEY (family_id)
        REFERENCES business_auth.oauth_families (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_grants_code FOREIGN KEY (code_id)
        REFERENCES business_auth.oauth_codes (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_grants_parent FOREIGN KEY (parent_grant_id)
        REFERENCES business_auth.oauth_grants (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_grants_client FOREIGN KEY (client_id)
        REFERENCES business_auth.clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_grants_delegation FOREIGN KEY (delegation_client_id)
        REFERENCES business_auth.oauth_delegation_clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_grants_operation FOREIGN KEY (operation_grant_id)
        REFERENCES business_auth.oauth_delegation_operations (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_grants_subject FOREIGN KEY (subject_principal_id, principal_type)
        REFERENCES business_auth.principals (id, kind) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_grants_actor FOREIGN KEY (actor_principal_id, actor_kind)
        REFERENCES business_auth.principals (id, kind) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_grants_tenant FOREIGN KEY (tenant_id)
        REFERENCES business_auth.tenants (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_grants_assignment FOREIGN KEY (assignment_id)
        REFERENCES business_auth.assignments (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_grants_session FOREIGN KEY (session_id)
        REFERENCES business_auth.sessions (sid) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_grants_entry FOREIGN KEY (entry_id)
        REFERENCES business_auth.client_entries (entry_id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_grants_binding FOREIGN KEY (provider_binding_id)
        REFERENCES business_auth.provider_bindings (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_grants_link FOREIGN KEY (identity_link_id)
        REFERENCES business_auth.identity_links (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_grants_signing_key FOREIGN KEY (signing_key_id)
        REFERENCES business_auth.oauth_signing_keys (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_oauth_grants_type CHECK (
        (grant_type = 'client_credentials' AND principal_type = 'service'
            AND code_id IS NULL AND parent_grant_id IS NULL AND session_id IS NULL AND session_revision IS NULL
            AND context_revision IS NULL AND actor_principal_id IS NULL AND entry_id IS NULL
            AND provider_binding_id IS NULL AND identity_link_id IS NULL AND client_kid IS NOT NULL
            AND delegation_client_id IS NULL AND operation_grant_id IS NULL AND generation IS NULL)
        OR (grant_type IN ('authorization_code', 'session') AND principal_type = 'human'
            AND (grant_type = 'authorization_code') = (code_id IS NOT NULL)
            AND parent_grant_id IS NULL AND session_id IS NOT NULL AND session_revision IS NOT NULL
            AND context_revision IS NOT NULL AND entry_id IS NOT NULL AND provider_binding_id IS NOT NULL
            AND identity_link_id IS NOT NULL AND client_kid IS NULL
            AND delegation_client_id IS NULL AND operation_grant_id IS NULL AND generation IS NULL)
        OR (grant_type IN ('delegation_subject', 'token_exchange') AND principal_type = 'human'
            AND code_id IS NULL AND (grant_type = 'token_exchange') = (parent_grant_id IS NOT NULL)
            AND session_id IS NOT NULL AND session_revision IS NOT NULL AND context_revision IS NOT NULL
            AND actor_principal_id IS NULL AND entry_id IS NOT NULL AND provider_binding_id IS NOT NULL
            AND identity_link_id IS NOT NULL AND delegation_client_id IS NOT NULL AND delegation_owner_epoch IS NOT NULL
            AND operation_grant_id IS NOT NULL AND generation IS NOT NULL
            AND (grant_type = 'token_exchange') = (client_kid IS NOT NULL))
    ),
    CONSTRAINT chk_business_oauth_grants_actor CHECK (
        (actor_principal_id IS NULL AND actor_kind IS NULL)
        OR (actor_principal_id IS NOT NULL AND actor_kind = 'human' AND actor_principal_id <> subject_principal_id)
    ),
    CONSTRAINT chk_business_oauth_grants_scope CHECK (
        (scope = 'tenant' AND tenant_id IS NOT NULL) OR (scope = 'business' AND tenant_id IS NULL)
    ),
    CONSTRAINT chk_business_oauth_grants_text CHECK (
        char_length(audience) <= 512 AND audience ~ '^https://[^\s#?*]+$'
        AND btrim(role_code) <> '' AND char_length(role_code) <= 96
        AND (client_kid IS NULL OR char_length(client_kid) BETWEEN 1 AND 128)
        AND jsonb_typeof(pins_json) = 'object' AND octet_length(pins_json::text) <= 65536
    ),
    CONSTRAINT chk_business_oauth_grants_state CHECK (
        (state = 'ACTIVE' AND revoked_at IS NULL) OR (state = 'REVOKED' AND revoked_at IS NOT NULL)
    ),
    CONSTRAINT chk_business_oauth_grants_revisions CHECK (
        client_revision >= 1 AND assignment_revision >= 1 AND authorization_epoch >= 1 AND restore_epoch >= 1
        AND revision >= 1 AND (session_revision IS NULL OR session_revision >= 1)
        AND (context_revision IS NULL OR context_revision >= 1) AND (generation IS NULL OR generation >= 1)
        AND (delegation_owner_epoch IS NULL OR delegation_owner_epoch >= 1)
    ),
    CONSTRAINT chk_business_oauth_grants_expiry CHECK (
        expires_at > issued_at AND expires_at <= issued_at + INTERVAL '15 minutes'
    )
);

CREATE INDEX idx_business_oauth_grants_family ON business_auth.oauth_grants (family_id, state);
CREATE INDEX idx_business_oauth_grants_client ON business_auth.oauth_grants (client_id, client_kid, state);
CREATE INDEX idx_business_oauth_grants_subject ON business_auth.oauth_grants (subject_principal_id, state);
CREATE INDEX idx_business_oauth_grants_assignment ON business_auth.oauth_grants (assignment_id, state);
CREATE INDEX idx_business_oauth_grants_signing_key ON business_auth.oauth_grants (signing_key_id, state);
CREATE INDEX idx_business_oauth_grants_expiry ON business_auth.oauth_grants (expires_at, id);
CREATE INDEX idx_business_oauth_grants_session
    ON business_auth.oauth_grants (session_id, state) WHERE session_id IS NOT NULL;
CREATE INDEX idx_business_oauth_grants_actor
    ON business_auth.oauth_grants (actor_principal_id, state) WHERE actor_principal_id IS NOT NULL;
CREATE INDEX idx_business_oauth_grants_parent
    ON business_auth.oauth_grants (parent_grant_id) WHERE parent_grant_id IS NOT NULL;
CREATE INDEX idx_business_oauth_grants_tenant
    ON business_auth.oauth_grants (tenant_id, state) WHERE tenant_id IS NOT NULL;
CREATE INDEX idx_business_oauth_grants_delegation
    ON business_auth.oauth_grants (delegation_client_id, state) WHERE delegation_client_id IS NOT NULL;

-- One use per (client, jti) of a client assertion, kept until the assertion itself has expired. The client is a
-- confidential client or a delegated backend, so the id is not a foreign key to either.
CREATE TABLE business_auth.oauth_assertion_ids (
    client_id   UUID        NOT NULL,
    jti_digest  BYTEA       NOT NULL,
    consumed_at TIMESTAMPTZ NOT NULL,
    expires_at  TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_business_oauth_assertion_ids PRIMARY KEY (client_id, jti_digest),
    CONSTRAINT chk_business_oauth_assertion_ids_digest CHECK (octet_length(jti_digest) = 32),
    CONSTRAINT chk_business_oauth_assertion_ids_expiry CHECK (expires_at > consumed_at)
);

CREATE INDEX idx_business_oauth_assertion_ids_expiry ON business_auth.oauth_assertion_ids (expires_at);

-- ---------------------------------------------------------------------------
-- 6. Closure receipts, issuer key commands and write provenance
-- ---------------------------------------------------------------------------

CREATE TABLE business_auth.oauth_revocations (
    id                   UUID        NOT NULL,
    trigger_kind         TEXT        NOT NULL,
    command_key          BYTEA       NOT NULL,
    command_digest       BYTEA       NOT NULL,
    origin_kind          TEXT        NOT NULL,
    origin_client_id     UUID        NULL,
    origin_operator_ref  TEXT        NULL,
    subject_principal_id UUID        NULL,
    correlation_id       TEXT        NOT NULL,
    state                TEXT        NOT NULL DEFAULT 'PENDING',
    attempts             INTEGER     NOT NULL DEFAULT 0,
    next_attempt_at      TIMESTAMPTZ NOT NULL,
    lease_id             UUID        NULL,
    lease_until          TIMESTAMPTZ NULL,
    created_at           TIMESTAMPTZ NOT NULL,
    -- Set with the last batch of targets: an unsealed receipt may still gain targets and never settles.
    sealed_at            TIMESTAMPTZ NULL,
    settled_at           TIMESTAMPTZ NULL,

    CONSTRAINT pk_business_oauth_revocations PRIMARY KEY (id),
    CONSTRAINT uq_business_oauth_revocations_command UNIQUE (command_key),
    CONSTRAINT fk_business_oauth_revocations_subject FOREIGN KEY (subject_principal_id)
        REFERENCES business_auth.principals (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_oauth_revocations_digests CHECK (
        octet_length(command_key) = 32 AND octet_length(command_digest) = 32
    ),
    CONSTRAINT chk_business_oauth_revocations_trigger CHECK (
        (trigger_kind = 'token_revoke' AND origin_kind = 'client'
            AND origin_client_id IS NOT NULL AND subject_principal_id IS NOT NULL AND origin_operator_ref IS NULL)
        -- The code of a verified identity without a link names nobody, and its replay still ends what it opened.
        OR (trigger_kind = 'code_replay' AND origin_kind = 'client'
            AND origin_client_id IS NOT NULL AND origin_operator_ref IS NULL)
        OR (trigger_kind = 'signing_key_retirement' AND origin_kind = 'host'
            AND origin_client_id IS NULL AND subject_principal_id IS NULL AND origin_operator_ref IS NOT NULL)
        OR (trigger_kind = 'consent_withdrawal' AND origin_kind = 'human'
            AND origin_client_id IS NULL AND subject_principal_id IS NOT NULL AND origin_operator_ref IS NULL)
    ),
    CONSTRAINT chk_business_oauth_revocations_text CHECK (
        btrim(correlation_id) <> '' AND char_length(correlation_id) <= 128
        AND (origin_operator_ref IS NULL
            OR (btrim(origin_operator_ref) <> '' AND char_length(origin_operator_ref) <= 256))
    ),
    CONSTRAINT chk_business_oauth_revocations_state CHECK (
        (state = 'PENDING' AND settled_at IS NULL)
        OR (state = 'SETTLED' AND settled_at IS NOT NULL AND lease_id IS NULL AND sealed_at IS NOT NULL)
        OR (state = 'CONFLICT' AND settled_at IS NOT NULL AND lease_id IS NULL)
    ),
    CONSTRAINT chk_business_oauth_revocations_lease CHECK ((lease_id IS NULL) = (lease_until IS NULL)),
    CONSTRAINT chk_business_oauth_revocations_attempts CHECK (attempts BETWEEN 0 AND 1000000)
);

CREATE INDEX idx_business_oauth_revocations_due
    ON business_auth.oauth_revocations (next_attempt_at, id) WHERE state = 'PENDING';
CREATE INDEX idx_business_oauth_revocations_subject
    ON business_auth.oauth_revocations (subject_principal_id) WHERE subject_principal_id IS NOT NULL;

CREATE TABLE business_auth.oauth_revocation_targets (
    revocation_id   UUID        NOT NULL,
    target_kind     TEXT        NOT NULL,
    target_id       TEXT        NOT NULL,
    target_revision BIGINT      NOT NULL,
    transition_id   UUID        NULL,
    settled_at      TIMESTAMPTZ NULL,

    CONSTRAINT pk_business_oauth_revocation_targets PRIMARY KEY (revocation_id, target_kind, target_id),
    CONSTRAINT uq_business_oauth_revocation_targets_transition UNIQUE (transition_id),
    CONSTRAINT fk_business_oauth_revocation_targets_revocation FOREIGN KEY (revocation_id)
        REFERENCES business_auth.oauth_revocations (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_revocation_targets_transition FOREIGN KEY (transition_id)
        REFERENCES public.write_transitions (transition_id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_oauth_revocation_targets_kind CHECK (
        target_kind IN ('code_child', 'consent', 'service', 'signing_key')
    ),
    CONSTRAINT chk_business_oauth_revocation_targets_id CHECK (btrim(target_id) <> '' AND char_length(target_id) <= 256),
    CONSTRAINT chk_business_oauth_revocation_targets_revision CHECK (target_revision >= 1),
    CONSTRAINT chk_business_oauth_revocation_targets_settled CHECK (settled_at IS NULL OR transition_id IS NOT NULL)
);

CREATE INDEX idx_business_oauth_revocation_targets_target
    ON business_auth.oauth_revocation_targets (target_kind, target_id);

CREATE TABLE business_auth.oauth_issuer_key_commands (
    command_id            UUID        NOT NULL,
    command_digest        BYTEA       NOT NULL,
    action                TEXT        NOT NULL,
    deployment_id         UUID        NOT NULL,
    jwt_type              TEXT        NOT NULL,
    target_kid            TEXT        NOT NULL,
    expected_key_revision BIGINT      NOT NULL,
    reason_code           TEXT        NOT NULL,
    operator_ref          TEXT        NOT NULL,
    evidence_digest       BYTEA       NOT NULL,
    evidence_valid_from   TIMESTAMPTZ NOT NULL,
    evidence_valid_until  TIMESTAMPTZ NOT NULL,
    accepted_at           TIMESTAMPTZ NOT NULL,
    correlation_id        TEXT        NOT NULL,
    state                 TEXT        NOT NULL DEFAULT 'PENDING',
    progress              TEXT        NOT NULL DEFAULT 'ACCEPTED',
    result_key_revision   BIGINT      NULL,
    replacement_kid       TEXT        NULL,
    revocation_id         UUID        NULL,
    outcome_reason        TEXT        NULL,
    completed_at          TIMESTAMPTZ NULL,

    CONSTRAINT pk_business_oauth_issuer_key_commands PRIMARY KEY (command_id),
    CONSTRAINT uq_business_oauth_issuer_key_commands_revocation UNIQUE (revocation_id),
    CONSTRAINT fk_business_oauth_issuer_key_commands_target FOREIGN KEY (target_kid)
        REFERENCES business_auth.oauth_signing_keys (kid) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_issuer_key_commands_replacement FOREIGN KEY (replacement_kid)
        REFERENCES business_auth.oauth_signing_keys (kid) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_issuer_key_commands_revocation FOREIGN KEY (revocation_id)
        REFERENCES business_auth.oauth_revocations (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_oauth_issuer_key_commands_digests CHECK (
        octet_length(command_digest) = 32 AND octet_length(evidence_digest) = 32
    ),
    CONSTRAINT chk_business_oauth_issuer_key_commands_action CHECK (action IN ('rotate', 'revoke')),
    CONSTRAINT chk_business_oauth_issuer_key_commands_type CHECK (jwt_type = 'dp-business+jwt'),
    CONSTRAINT chk_business_oauth_issuer_key_commands_text CHECK (
        reason_code ~ '^[a-z][a-z0-9_]{0,63}$'
        AND btrim(operator_ref) <> '' AND char_length(operator_ref) <= 256
        AND btrim(correlation_id) <> '' AND char_length(correlation_id) <= 128
        AND (outcome_reason IS NULL OR outcome_reason ~ '^[a-z][a-z0-9_]{0,63}$')
    ),
    CONSTRAINT chk_business_oauth_issuer_key_commands_evidence CHECK (
        evidence_valid_from < evidence_valid_until
        AND accepted_at >= evidence_valid_from AND accepted_at < evidence_valid_until
    ),
    CONSTRAINT chk_business_oauth_issuer_key_commands_state CHECK (
        (state = 'PENDING' AND completed_at IS NULL)
        OR (state = 'APPLIED' AND completed_at IS NOT NULL AND progress = 'KEY_APPLIED' AND result_key_revision IS NOT NULL)
        OR (state = 'CONFLICT' AND completed_at IS NOT NULL AND outcome_reason IS NOT NULL)
    ),
    CONSTRAINT chk_business_oauth_issuer_key_commands_progress CHECK (
        progress IN ('ACCEPTED', 'REPLACEMENT_DUE', 'KEY_APPLIED')
        AND (progress = 'ACCEPTED' OR result_key_revision IS NOT NULL)
    ),
    CONSTRAINT chk_business_oauth_issuer_key_commands_revisions CHECK (
        expected_key_revision >= 1 AND (result_key_revision IS NULL OR result_key_revision >= 1)
    )
);

CREATE INDEX idx_business_oauth_issuer_key_commands_pending
    ON business_auth.oauth_issuer_key_commands (accepted_at, command_id) WHERE state = 'PENDING';

CREATE TABLE business_auth.oauth_write_provenance (
    decision_id UUID        NOT NULL,
    grant_id    UUID        NOT NULL,
    pins_digest BYTEA       NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),

    CONSTRAINT pk_business_oauth_write_provenance PRIMARY KEY (decision_id),
    CONSTRAINT fk_business_oauth_write_provenance_decision FOREIGN KEY (decision_id)
        REFERENCES public.write_admissions (decision_id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_oauth_write_provenance_grant FOREIGN KEY (grant_id)
        REFERENCES business_auth.oauth_grants (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_oauth_write_provenance_digest CHECK (octet_length(pins_digest) = 32)
);

CREATE INDEX idx_business_oauth_write_provenance_grant ON business_auth.oauth_write_provenance (grant_id);

-- ---------------------------------------------------------------------------
-- 7. Least-privilege grants for the runtime login
-- ---------------------------------------------------------------------------

REVOKE ALL ON TABLE
    business_auth.oauth_delegation_clients,
    business_auth.oauth_delegation_keys,
    business_auth.oauth_delegation_operations,
    business_auth.oauth_signing_keys,
    business_auth.oauth_attempts,
    business_auth.oauth_sign_in_proofs,
    business_auth.oauth_families,
    business_auth.oauth_codes,
    business_auth.opening_grants,
    business_auth.session_bearers,
    business_auth.page_proofs,
    business_auth.oauth_grants,
    business_auth.oauth_assertion_ids,
    business_auth.oauth_revocations,
    business_auth.oauth_revocation_targets,
    business_auth.oauth_issuer_key_commands,
    business_auth.oauth_write_provenance
FROM PUBLIC, "${runtimeRole}";

-- Registrations, keys, receipts and provenance are never physically deleted.
GRANT SELECT, INSERT, UPDATE ON TABLE
    business_auth.oauth_delegation_clients,
    business_auth.oauth_delegation_keys,
    business_auth.oauth_delegation_operations,
    business_auth.oauth_signing_keys,
    business_auth.oauth_revocations,
    business_auth.oauth_revocation_targets,
    business_auth.oauth_issuer_key_commands
TO "${runtimeRole}";

GRANT SELECT, INSERT ON TABLE business_auth.oauth_write_provenance TO "${runtimeRole}";

-- The retention step removes expired protocol evidence that nothing still references.
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
    business_auth.oauth_attempts,
    business_auth.oauth_sign_in_proofs,
    business_auth.oauth_families,
    business_auth.oauth_codes,
    business_auth.opening_grants,
    business_auth.session_bearers,
    business_auth.page_proofs,
    business_auth.oauth_grants,
    business_auth.oauth_assertion_ids
TO "${runtimeRole}";
