-- =============================================================================
-- V81 — System OAuth issuer: registrations, sign-in ceremonies, attempts,
-- codes, grants, keys and closure receipts (#1239, dp-auth-phase-2 A02a,
-- metadata-db.md §4.104 / §7.22)
--
-- Environment-local state in `public`, applied on both standalone and
-- Business-enabled installations. No DDL or foreign keys into `business_auth`;
-- Business keeps its own copies in Business V7.
--
--   registrations  oauth_system_clients, _services, _service_keys,
--                  _delegation_keys, _admissions
--   sign-in        oauth_system_ceremonies, oauth_system_origin_authorities
--   protocol       oauth_attempts, oauth_families, oauth_codes, oauth_grants,
--                  oauth_grant_authorities, oauth_assertion_ids
--   keys           oauth_signing_keys, oauth_issuer_key_commands
--   closure        oauth_revocations, oauth_revocation_targets,
--                  oauth_write_provenance
--
-- Nothing is registered, admitted or signed here: every table starts empty, an
-- unprovisioned client cannot obtain a credential, and the first signing key is
-- created only by the first authorized mint. High-entropy values are stored as
-- SHA-256 digests; a value that must be read back is sealed (SecretSealer).
--
-- write_transitions gains the stored-only proof discriminator `oauth_internal`:
-- a maintenance row with no public proof. V73's rows and the rules of `browser`
-- and `admin` proofs keep their meaning.
-- =============================================================================

-- A service mapping references a user by id AND kind, so a person can never be mapped as a service.
ALTER TABLE public.users
    ADD CONSTRAINT uq_users_id_kind UNIQUE (id, kind);

-- ---------------------------------------------------------------------------
-- 1. System client registrations
-- ---------------------------------------------------------------------------

CREATE TABLE public.oauth_system_clients (
    id             UUID        NOT NULL,
    profile        TEXT        NOT NULL,
    kind           TEXT        NOT NULL,
    label          TEXT        NOT NULL,
    resource       TEXT        NOT NULL,
    origin         TEXT        NULL,
    redirects_json JSONB       NOT NULL DEFAULT '[]'::jsonb,
    owner_user_id  UUID        NOT NULL,
    owner_kind     TEXT        NOT NULL DEFAULT 'human',
    owner_epoch    BIGINT      NOT NULL,
    state          TEXT        NOT NULL DEFAULT 'ACTIVE',
    -- Security identity of this registration: an entry approved for one incarnation never resolves for another.
    incarnation    BIGINT      NOT NULL DEFAULT 1,
    -- Management revision: moves on every change, a label included. Never compared as the incarnation.
    revision       BIGINT      NOT NULL DEFAULT 1,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    revoked_at     TIMESTAMPTZ NULL,

    CONSTRAINT pk_oauth_system_clients PRIMARY KEY (id),
    CONSTRAINT uq_oauth_system_clients_id_kind UNIQUE (id, kind),
    CONSTRAINT fk_oauth_system_clients_owner FOREIGN KEY (owner_user_id, owner_kind)
        REFERENCES public.users (id, kind) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_system_clients_owner_kind CHECK (owner_kind = 'human'),
    CONSTRAINT chk_oauth_system_clients_profile CHECK (
        (kind = 'browser' AND profile IN ('serving_browser', 'mcp_browser'))
        OR (kind = 'native' AND profile IN ('serving_native', 'mcp_native'))
        OR (kind = 'confidential' AND profile IN ('serving_service', 'mcp_service', 'promotion_peer'))
        OR (kind = 'delegation' AND profile = 'serving_delegation')
    ),
    CONSTRAINT chk_oauth_system_clients_label CHECK (btrim(label) <> '' AND char_length(label) <= 256),
    CONSTRAINT chk_oauth_system_clients_resource CHECK (
        char_length(resource) <= 512 AND resource ~ '^https://[^\s#?*]+$'
    ),
    CONSTRAINT chk_oauth_system_clients_origin CHECK (
        (kind = 'browser' AND origin IS NOT NULL AND char_length(origin) <= 512
            AND origin ~ '^https://[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:[0-9]{1,5})?$')
        OR (kind <> 'browser' AND origin IS NULL)
    ),
    CONSTRAINT chk_oauth_system_clients_redirects CHECK (
        jsonb_typeof(redirects_json) = 'array'
        AND octet_length(redirects_json::text) <= 16384
        AND ((kind IN ('browser', 'native') AND jsonb_array_length(redirects_json) BETWEEN 1 AND 16)
            OR (kind IN ('confidential', 'delegation') AND jsonb_array_length(redirects_json) = 0))
    ),
    CONSTRAINT chk_oauth_system_clients_state CHECK (state IN ('ACTIVE', 'DISABLED', 'REVOKED')),
    CONSTRAINT chk_oauth_system_clients_revoked CHECK ((state = 'REVOKED') = (revoked_at IS NOT NULL)),
    CONSTRAINT chk_oauth_system_clients_revisions CHECK (owner_epoch >= 1 AND incarnation >= 1 AND revision >= 1)
);

CREATE INDEX idx_oauth_system_clients_owner
    ON public.oauth_system_clients (owner_user_id, state);

-- One dedicated service identity per registration; a retired identity is never handed to another registration.
CREATE TABLE public.oauth_system_services (
    id          UUID        NOT NULL,
    client_id   UUID        NOT NULL,
    client_kind TEXT        NOT NULL DEFAULT 'confidential',
    user_id     UUID        NOT NULL,
    user_kind   TEXT        NOT NULL DEFAULT 'service',
    state       TEXT        NOT NULL DEFAULT 'ACTIVE',
    revision    BIGINT      NOT NULL DEFAULT 1,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    revoked_at  TIMESTAMPTZ NULL,

    CONSTRAINT pk_oauth_system_services PRIMARY KEY (id),
    CONSTRAINT uq_oauth_system_services_client UNIQUE (client_id),
    CONSTRAINT uq_oauth_system_services_user UNIQUE (user_id),
    CONSTRAINT fk_oauth_system_services_client FOREIGN KEY (client_id, client_kind)
        REFERENCES public.oauth_system_clients (id, kind) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_system_services_user FOREIGN KEY (user_id, user_kind)
        REFERENCES public.users (id, kind) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_system_services_kinds CHECK (client_kind = 'confidential' AND user_kind = 'service'),
    CONSTRAINT chk_oauth_system_services_state CHECK (state IN ('ACTIVE', 'DISABLED', 'REVOKED')),
    CONSTRAINT chk_oauth_system_services_revoked CHECK ((state = 'REVOKED') = (revoked_at IS NOT NULL)),
    CONSTRAINT chk_oauth_system_services_revision CHECK (revision >= 1)
);

-- RSA verification pins of a confidential service client. Public parameters only; two pins overlap during rotation.
CREATE TABLE public.oauth_system_service_keys (
    id              UUID        NOT NULL,
    client_id       UUID        NOT NULL,
    client_kind     TEXT        NOT NULL DEFAULT 'confidential',
    kid             TEXT        NOT NULL,
    public_jwk_json JSONB       NOT NULL,
    state           TEXT        NOT NULL DEFAULT 'ACTIVE',
    valid_from      TIMESTAMPTZ NOT NULL,
    valid_until     TIMESTAMPTZ NOT NULL,
    retired_at      TIMESTAMPTZ NULL,
    revision        BIGINT      NOT NULL DEFAULT 1,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_oauth_system_service_keys PRIMARY KEY (id),
    CONSTRAINT uq_oauth_system_service_keys_kid UNIQUE (client_id, kid),
    CONSTRAINT fk_oauth_system_service_keys_client FOREIGN KEY (client_id, client_kind)
        REFERENCES public.oauth_system_clients (id, kind) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_system_service_keys_kind CHECK (client_kind = 'confidential'),
    CONSTRAINT chk_oauth_system_service_keys_kid CHECK (btrim(kid) <> '' AND char_length(kid) <= 128),
    CONSTRAINT chk_oauth_system_service_keys_jwk CHECK (
        jsonb_typeof(public_jwk_json) = 'object'
        AND public_jwk_json ->> 'kty' = 'RSA'
        AND public_jwk_json ->> 'kid' = kid
        AND public_jwk_json ? 'n' AND public_jwk_json ? 'e'
        AND NOT public_jwk_json ?| ARRAY['d', 'p', 'q', 'dp', 'dq', 'qi', 'oth', 'k', 'jku', 'x5u', 'x5c']
        AND octet_length(public_jwk_json::text) <= 4096
    ),
    CONSTRAINT chk_oauth_system_service_keys_state CHECK (state IN ('ACTIVE', 'RETIRED')),
    CONSTRAINT chk_oauth_system_service_keys_validity CHECK (valid_until > valid_from),
    CONSTRAINT chk_oauth_system_service_keys_retired CHECK ((state = 'RETIRED') = (retired_at IS NOT NULL)),
    CONSTRAINT chk_oauth_system_service_keys_revision CHECK (revision >= 1)
);

CREATE TABLE public.oauth_system_delegation_keys (
    id              UUID        NOT NULL,
    client_id       UUID        NOT NULL,
    client_kind     TEXT        NOT NULL DEFAULT 'delegation',
    kid             TEXT        NOT NULL,
    public_jwk_json JSONB       NOT NULL,
    state           TEXT        NOT NULL DEFAULT 'ACTIVE',
    valid_from      TIMESTAMPTZ NOT NULL,
    valid_until     TIMESTAMPTZ NOT NULL,
    retired_at      TIMESTAMPTZ NULL,
    revision        BIGINT      NOT NULL DEFAULT 1,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_oauth_system_delegation_keys PRIMARY KEY (id),
    CONSTRAINT uq_oauth_system_delegation_keys_kid UNIQUE (client_id, kid),
    CONSTRAINT fk_oauth_system_delegation_keys_client FOREIGN KEY (client_id, client_kind)
        REFERENCES public.oauth_system_clients (id, kind) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_system_delegation_keys_kind CHECK (client_kind = 'delegation'),
    CONSTRAINT chk_oauth_system_delegation_keys_kid CHECK (btrim(kid) <> '' AND char_length(kid) <= 128),
    CONSTRAINT chk_oauth_system_delegation_keys_jwk CHECK (
        jsonb_typeof(public_jwk_json) = 'object'
        AND public_jwk_json ->> 'kty' = 'RSA'
        AND public_jwk_json ->> 'kid' = kid
        AND public_jwk_json ? 'n' AND public_jwk_json ? 'e'
        AND NOT public_jwk_json ?| ARRAY['d', 'p', 'q', 'dp', 'dq', 'qi', 'oth', 'k', 'jku', 'x5u', 'x5c']
        AND octet_length(public_jwk_json::text) <= 4096
    ),
    CONSTRAINT chk_oauth_system_delegation_keys_state CHECK (state IN ('ACTIVE', 'RETIRED')),
    CONSTRAINT chk_oauth_system_delegation_keys_validity CHECK (valid_until > valid_from),
    CONSTRAINT chk_oauth_system_delegation_keys_retired CHECK ((state = 'RETIRED') = (retired_at IS NOT NULL)),
    CONSTRAINT chk_oauth_system_delegation_keys_revision CHECK (revision >= 1)
);

-- The immutable admission of one subject under one client: one workspace and one role ceiling, or the instance scope.
CREATE TABLE public.oauth_system_admissions (
    id              UUID        NOT NULL,
    client_id       UUID        NOT NULL,
    subject_user_id UUID        NOT NULL,
    scope           TEXT        NOT NULL,
    workspace_id    UUID        NULL,
    role_ceiling    TEXT        NULL,
    state           TEXT        NOT NULL DEFAULT 'ACTIVE',
    revision        BIGINT      NOT NULL DEFAULT 1,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    ended_at        TIMESTAMPTZ NULL,

    CONSTRAINT pk_oauth_system_admissions PRIMARY KEY (id),
    CONSTRAINT fk_oauth_system_admissions_client FOREIGN KEY (client_id)
        REFERENCES public.oauth_system_clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_system_admissions_subject FOREIGN KEY (subject_user_id)
        REFERENCES public.users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_system_admissions_workspace FOREIGN KEY (workspace_id)
        REFERENCES public.workspaces (id) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_system_admissions_scope CHECK (
        (scope = 'workspace' AND workspace_id IS NOT NULL AND role_ceiling IS NOT NULL
            AND role_ceiling IN ('viewer', 'author', 'promoter', 'workspace_admin'))
        OR (scope = 'system' AND workspace_id IS NULL AND role_ceiling IS NULL)
    ),
    CONSTRAINT chk_oauth_system_admissions_state CHECK (state IN ('ACTIVE', 'ENDED')),
    CONSTRAINT chk_oauth_system_admissions_ended CHECK ((state = 'ENDED') = (ended_at IS NOT NULL)),
    CONSTRAINT chk_oauth_system_admissions_revision CHECK (revision >= 1)
);

CREATE UNIQUE INDEX uq_oauth_system_admissions_live_workspace
    ON public.oauth_system_admissions (client_id, subject_user_id, workspace_id)
    WHERE state = 'ACTIVE' AND scope = 'workspace';

CREATE UNIQUE INDEX uq_oauth_system_admissions_live_system
    ON public.oauth_system_admissions (client_id, subject_user_id)
    WHERE state = 'ACTIVE' AND scope = 'system';

CREATE INDEX idx_oauth_system_admissions_subject
    ON public.oauth_system_admissions (subject_user_id, state);

CREATE INDEX idx_oauth_system_admissions_workspace
    ON public.oauth_system_admissions (workspace_id, state)
    WHERE workspace_id IS NOT NULL;

-- #1338 left this parent open: a System entry now names a registered System client.
ALTER TABLE public.auth_system_entries
    ADD CONSTRAINT fk_auth_system_entries_client FOREIGN KEY (client_id)
        REFERENCES public.oauth_system_clients (id) ON DELETE RESTRICT;

-- ---------------------------------------------------------------------------
-- 2. System sign-in ceremonies and the authorities they originate
-- ---------------------------------------------------------------------------

-- One completed management sign-in. It proved a verified authenticator at its factor epoch or, where MFA is not required
-- (#1417), no authenticator, with the member's revocation epoch at the primary step (0 with no factor row). Exactly one of
-- the two is set and never changes. Every reissue of its cookie keeps this id, this account and this absolute expiry.
CREATE TABLE public.oauth_system_ceremonies (
    id                UUID        NOT NULL,
    member_id         UUID        NOT NULL,
    origin            TEXT        NOT NULL,
    login_method      TEXT        NOT NULL,
    provider_id       UUID        NULL,
    provider_revision BIGINT      NULL,
    factor_epoch      INTEGER     NULL,
    revocation_epoch  INTEGER     NULL,
    state             TEXT        NOT NULL DEFAULT 'LIVE',
    revision          BIGINT      NOT NULL DEFAULT 1,
    created_at        TIMESTAMPTZ NOT NULL,
    expires_at        TIMESTAMPTZ NOT NULL,
    closed_at         TIMESTAMPTZ NULL,
    close_cause       TEXT        NULL,
    -- The closure receipt: a repeated logout joins its own, one factor change names one receipt for every sign-in it ends.
    receipt_id        UUID        NULL,

    CONSTRAINT pk_oauth_system_ceremonies PRIMARY KEY (id),
    CONSTRAINT fk_oauth_system_ceremonies_member FOREIGN KEY (member_id)
        REFERENCES public.users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_system_ceremonies_provider FOREIGN KEY (provider_id)
        REFERENCES public.auth_providers (id) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_system_ceremonies_origin CHECK (btrim(origin) <> '' AND char_length(origin) <= 512),
    CONSTRAINT chk_oauth_system_ceremonies_method CHECK (
        (login_method = 'pwd' AND provider_id IS NULL AND provider_revision IS NULL)
        OR (login_method = 'oidc' AND (provider_id IS NULL) = (provider_revision IS NULL))
    ),
    CONSTRAINT chk_oauth_system_ceremonies_state CHECK (state IN ('LIVE', 'CLOSED')),
    CONSTRAINT chk_oauth_system_ceremonies_closed CHECK (
        (state = 'LIVE' AND closed_at IS NULL AND close_cause IS NULL AND receipt_id IS NULL)
        OR (state = 'CLOSED' AND closed_at IS NOT NULL AND receipt_id IS NOT NULL
            AND close_cause IN ('logout', 'factor_replaced', 'factor_reset', 'expired'))
    ),
    CONSTRAINT chk_oauth_system_ceremonies_account CHECK (
        num_nulls(factor_epoch, revocation_epoch) = 1
        AND (factor_epoch IS NULL OR factor_epoch >= 1) AND (revocation_epoch IS NULL OR revocation_epoch >= 0)
    ),
    CONSTRAINT chk_oauth_system_ceremonies_revisions CHECK (
        revision >= 1 AND (provider_revision IS NULL OR provider_revision >= 1)
    ),
    CONSTRAINT chk_oauth_system_ceremonies_expiry CHECK (expires_at > created_at)
);

CREATE UNIQUE INDEX uq_oauth_system_ceremonies_receipt
    ON public.oauth_system_ceremonies (receipt_id) WHERE close_cause = 'logout';

CREATE INDEX idx_oauth_system_ceremonies_member
    ON public.oauth_system_ceremonies (member_id, factor_epoch, state);

CREATE INDEX idx_oauth_system_ceremonies_expiry
    ON public.oauth_system_ceremonies (expires_at);

-- A step-up is bound to the sign-in that asked for it: another sign-in of the same member cannot complete it.
ALTER TABLE public.member_mfa_challenges
    ADD COLUMN ceremony_id UUID NULL,
    ADD CONSTRAINT chk_member_mfa_challenges_ceremony CHECK (ceremony_id IS NULL OR purpose = 'STEP_UP');

-- One authority per exact sign-in, client, entry, workspace, action and validity pins. An ended row stays until the
-- sign-in ends, so an outstanding code can never recreate the action it lost.
CREATE TABLE public.oauth_system_origin_authorities (
    id                       UUID        NOT NULL,
    ceremony_id              UUID        NOT NULL,
    member_id                UUID        NOT NULL,
    client_id                UUID        NOT NULL,
    entry_id                 UUID        NOT NULL,
    workspace_id             UUID        NOT NULL,
    action                   TEXT        NOT NULL,
    action_grant_id          UUID        NOT NULL,
    pins_json                JSONB       NOT NULL,
    pins_digest              BYTEA       NOT NULL,
    state                    TEXT        NOT NULL DEFAULT 'LIVE',
    revision                 BIGINT      NOT NULL DEFAULT 1,
    -- Moves only when the displayed set of dependent confirmations changes; never a validity pin.
    withdrawal_view_revision BIGINT      NOT NULL DEFAULT 1,
    created_at               TIMESTAMPTZ NOT NULL,
    expires_at               TIMESTAMPTZ NOT NULL,
    ended_at                 TIMESTAMPTZ NULL,
    end_cause                TEXT        NULL,

    CONSTRAINT pk_oauth_system_origin_authorities PRIMARY KEY (id),
    CONSTRAINT uq_oauth_system_origin_authorities_tuple
        UNIQUE (ceremony_id, client_id, entry_id, workspace_id, action, pins_digest),
    CONSTRAINT fk_oauth_system_origin_authorities_ceremony FOREIGN KEY (ceremony_id)
        REFERENCES public.oauth_system_ceremonies (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_system_origin_authorities_member FOREIGN KEY (member_id)
        REFERENCES public.users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_system_origin_authorities_client FOREIGN KEY (client_id)
        REFERENCES public.oauth_system_clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_system_origin_authorities_entry FOREIGN KEY (entry_id)
        REFERENCES public.auth_system_entries (entry_id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_system_origin_authorities_workspace FOREIGN KEY (workspace_id)
        REFERENCES public.workspaces (id) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_system_origin_authorities_action CHECK (btrim(action) <> '' AND char_length(action) <= 128),
    CONSTRAINT chk_oauth_system_origin_authorities_pins CHECK (
        jsonb_typeof(pins_json) = 'object' AND octet_length(pins_json::text) <= 16384 AND octet_length(pins_digest) = 32
    ),
    CONSTRAINT chk_oauth_system_origin_authorities_state CHECK (state IN ('LIVE', 'ENDED')),
    CONSTRAINT chk_oauth_system_origin_authorities_ended CHECK (
        (state = 'LIVE' AND ended_at IS NULL AND end_cause IS NULL)
        OR (state = 'ENDED' AND ended_at IS NOT NULL
            AND end_cause IN ('member_withdrawal', 'sign_in_closed', 'factor_changed', 'pin_changed'))
    ),
    CONSTRAINT chk_oauth_system_origin_authorities_revisions CHECK (revision >= 1 AND withdrawal_view_revision >= 1),
    CONSTRAINT chk_oauth_system_origin_authorities_expiry CHECK (expires_at > created_at)
);

CREATE INDEX idx_oauth_system_origin_authorities_member
    ON public.oauth_system_origin_authorities (member_id, state);

CREATE INDEX idx_oauth_system_origin_authorities_client
    ON public.oauth_system_origin_authorities (client_id, state);

-- ---------------------------------------------------------------------------
-- 3. Issuer signing keys
-- ---------------------------------------------------------------------------

CREATE TABLE public.oauth_signing_keys (
    id                     UUID        NOT NULL,
    kid                    TEXT        NOT NULL,
    jwt_type               TEXT        NOT NULL,
    state                  TEXT        NOT NULL,
    revision               BIGINT      NOT NULL DEFAULT 1,
    public_jwk_json        JSONB       NOT NULL,
    private_key_sealed     BYTEA       NULL,
    encryption_key_version SMALLINT    NULL,
    authorization_epoch    BIGINT      NOT NULL,
    last_issued_expires_at TIMESTAMPTZ NULL,
    created_at             TIMESTAMPTZ NOT NULL,
    rotated_at             TIMESTAMPTZ NULL,
    retired_at             TIMESTAMPTZ NULL,
    retire_cause           TEXT        NULL,

    CONSTRAINT pk_oauth_signing_keys PRIMARY KEY (id),
    CONSTRAINT uq_oauth_signing_keys_kid UNIQUE (kid),
    CONSTRAINT chk_oauth_signing_keys_type CHECK (jwt_type = 'dp-system+jwt'),
    CONSTRAINT chk_oauth_signing_keys_kid CHECK (kid ~ '^system-[0-9a-f-]{36}$'),
    CONSTRAINT chk_oauth_signing_keys_state CHECK (state IN ('SIGNING', 'VERIFYING', 'RETIRED', 'QUARANTINED')),
    CONSTRAINT chk_oauth_signing_keys_public CHECK (
        jsonb_typeof(public_jwk_json) = 'object'
        AND public_jwk_json ->> 'kty' = 'RSA'
        AND public_jwk_json ->> 'kid' = kid
        AND NOT public_jwk_json ?| ARRAY['d', 'p', 'q', 'dp', 'dq', 'qi', 'oth', 'k']
    ),
    -- Only the current signer holds private material; every other state has erased it.
    CONSTRAINT chk_oauth_signing_keys_material CHECK (
        (state = 'SIGNING' AND private_key_sealed IS NOT NULL AND octet_length(private_key_sealed) > 0
            AND encryption_key_version IS NOT NULL AND encryption_key_version BETWEEN 1 AND 255)
        OR (state <> 'SIGNING' AND private_key_sealed IS NULL AND encryption_key_version IS NULL)
    ),
    CONSTRAINT chk_oauth_signing_keys_retired CHECK (
        (state IN ('RETIRED', 'QUARANTINED') AND retired_at IS NOT NULL
            AND retire_cause IN ('rotated', 'revoked', 'restored'))
        OR (state IN ('SIGNING', 'VERIFYING') AND retired_at IS NULL AND retire_cause IS NULL)
    ),
    CONSTRAINT chk_oauth_signing_keys_rotated CHECK (state <> 'VERIFYING' OR rotated_at IS NOT NULL),
    CONSTRAINT chk_oauth_signing_keys_revisions CHECK (revision >= 1 AND authorization_epoch >= 1)
);

CREATE UNIQUE INDEX uq_oauth_signing_keys_one_signing
    ON public.oauth_signing_keys (jwt_type)
    WHERE state = 'SIGNING';

-- ---------------------------------------------------------------------------
-- 4. Attempts, families, codes and grants
-- ---------------------------------------------------------------------------

-- One authorization request, bound to the browser that started it until its code is issued.
CREATE TABLE public.oauth_attempts (
    id                     UUID        NOT NULL,
    purpose                TEXT        NOT NULL,
    locator_digest         BYTEA       NOT NULL,
    client_id              UUID        NOT NULL,
    client_incarnation     BIGINT      NOT NULL,
    resource               TEXT        NOT NULL,
    redirect_uri           TEXT        NOT NULL,
    origin                 TEXT        NULL,
    state_sealed           BYTEA       NOT NULL,
    encryption_key_version SMALLINT    NOT NULL,
    code_challenge         TEXT        NOT NULL,
    provider_id            UUID        NOT NULL,
    entry_id               UUID        NOT NULL,
    workspace_id           UUID        NULL,
    pins_json              JSONB       NOT NULL,
    selectors_json         JSONB       NULL,
    -- The login this attempt waits for: its pre-session, then the member and the sign-in with its account.
    challenge_id           UUID        NULL,
    member_id              UUID        NULL,
    ceremony_id            UUID        NULL,
    factor_epoch           INTEGER     NULL,
    revocation_epoch       INTEGER     NULL,
    authorization_epoch    BIGINT      NOT NULL,
    state                  TEXT        NOT NULL DEFAULT 'PENDING',
    revision               BIGINT      NOT NULL DEFAULT 1,
    created_at             TIMESTAMPTZ NOT NULL,
    expires_at             TIMESTAMPTZ NOT NULL,
    consumed_at            TIMESTAMPTZ NULL,

    CONSTRAINT pk_oauth_attempts PRIMARY KEY (id),
    CONSTRAINT uq_oauth_attempts_locator UNIQUE (locator_digest),
    CONSTRAINT fk_oauth_attempts_client FOREIGN KEY (client_id)
        REFERENCES public.oauth_system_clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_attempts_provider FOREIGN KEY (provider_id)
        REFERENCES public.auth_providers (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_attempts_entry FOREIGN KEY (entry_id)
        REFERENCES public.auth_system_entries (entry_id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_attempts_member FOREIGN KEY (member_id)
        REFERENCES public.users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_attempts_ceremony FOREIGN KEY (ceremony_id)
        REFERENCES public.oauth_system_ceremonies (id) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_attempts_purpose CHECK (
        (purpose = 'ordinary' AND selectors_json IS NULL)
        OR (purpose = 'system_delegation_pickup' AND selectors_json IS NOT NULL
            AND member_id IS NOT NULL AND ceremony_id IS NOT NULL AND workspace_id IS NOT NULL)
    ),
    CONSTRAINT chk_oauth_attempts_digest CHECK (octet_length(locator_digest) = 32),
    CONSTRAINT chk_oauth_attempts_request CHECK (
        char_length(resource) <= 512 AND char_length(redirect_uri) <= 1024 AND redirect_uri ~ '^https://[^\s#*]+$'
        AND (origin IS NULL OR char_length(origin) <= 512)
        AND octet_length(state_sealed) BETWEEN 1 AND 2048
        AND encryption_key_version BETWEEN 1 AND 255
        AND code_challenge ~ '^[A-Za-z0-9_-]{43}$'
    ),
    CONSTRAINT chk_oauth_attempts_pins CHECK (
        jsonb_typeof(pins_json) = 'object' AND octet_length(pins_json::text) <= 16384
        AND (selectors_json IS NULL
            OR (jsonb_typeof(selectors_json) = 'object' AND octet_length(selectors_json::text) <= 4096))
    ),
    CONSTRAINT chk_oauth_attempts_member CHECK (
        (member_id IS NULL AND ceremony_id IS NULL AND num_nulls(factor_epoch, revocation_epoch) = 2)
        OR (member_id IS NOT NULL AND ceremony_id IS NOT NULL AND num_nulls(factor_epoch, revocation_epoch) = 1
            AND (factor_epoch IS NULL OR factor_epoch >= 1) AND (revocation_epoch IS NULL OR revocation_epoch >= 0))
    ),
    CONSTRAINT chk_oauth_attempts_state CHECK (
        (state = 'PENDING' AND consumed_at IS NULL)
        OR (state IN ('CONSUMED', 'REFUSED') AND consumed_at IS NOT NULL)
    ),
    CONSTRAINT chk_oauth_attempts_revisions CHECK (
        client_incarnation >= 1 AND authorization_epoch >= 1 AND revision >= 1
    ),
    CONSTRAINT chk_oauth_attempts_expiry CHECK (
        expires_at > created_at AND expires_at <= created_at + INTERVAL '15 minutes'
    )
);

CREATE INDEX idx_oauth_attempts_expiry ON public.oauth_attempts (expires_at, id);
CREATE INDEX idx_oauth_attempts_client ON public.oauth_attempts (client_id, state);
CREATE INDEX idx_oauth_attempts_member
    ON public.oauth_attempts (member_id, factor_epoch) WHERE member_id IS NOT NULL;
CREATE INDEX idx_oauth_attempts_challenge
    ON public.oauth_attempts (challenge_id) WHERE challenge_id IS NOT NULL;

-- The unit of closure: one ordinary code child, one dedicated consent, or one service credential lineage. A closed
-- family is a tombstone; every grant that names it is refused from that commit on.
CREATE TABLE public.oauth_families (
    id                     UUID        NOT NULL,
    kind                   TEXT        NOT NULL,
    client_id              UUID        NOT NULL,
    subject_user_id        UUID        NOT NULL,
    ceremony_id            UUID        NULL,
    factor_epoch           INTEGER     NULL,
    revocation_epoch       INTEGER     NULL,
    authority_id           UUID        NULL,
    authorization_id       UUID        NULL,
    authorization_revision BIGINT      NULL,
    backend_client_id      UUID        NULL,
    -- Consent families only: the current generation and the subject token it pins (null before the first pickup).
    generation             BIGINT      NOT NULL DEFAULT 0,
    subject_token_id       UUID        NULL,
    state                  TEXT        NOT NULL DEFAULT 'OPEN',
    revision               BIGINT      NOT NULL DEFAULT 1,
    created_at             TIMESTAMPTZ NOT NULL,
    expires_at             TIMESTAMPTZ NOT NULL,
    closed_at              TIMESTAMPTZ NULL,
    close_cause            TEXT        NULL,

    CONSTRAINT pk_oauth_families PRIMARY KEY (id),
    CONSTRAINT uq_oauth_families_authorization UNIQUE (authorization_id),
    CONSTRAINT fk_oauth_families_client FOREIGN KEY (client_id)
        REFERENCES public.oauth_system_clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_families_subject FOREIGN KEY (subject_user_id)
        REFERENCES public.users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_families_ceremony FOREIGN KEY (ceremony_id)
        REFERENCES public.oauth_system_ceremonies (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_families_authority FOREIGN KEY (authority_id)
        REFERENCES public.oauth_system_origin_authorities (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_families_backend FOREIGN KEY (backend_client_id)
        REFERENCES public.oauth_system_clients (id) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_families_kind CHECK (
        (kind = 'code_child' AND ceremony_id IS NOT NULL AND num_nulls(factor_epoch, revocation_epoch) = 1
            AND authority_id IS NULL AND authorization_id IS NULL AND authorization_revision IS NULL
            AND backend_client_id IS NULL AND generation = 0 AND subject_token_id IS NULL)
        OR (kind = 'consent' AND ceremony_id IS NOT NULL AND num_nulls(factor_epoch, revocation_epoch) = 1
            AND authority_id IS NOT NULL AND authorization_id IS NOT NULL AND authorization_revision IS NOT NULL
            AND backend_client_id IS NOT NULL AND generation >= 0
            AND (generation = 0) = (subject_token_id IS NULL))
        OR (kind = 'service' AND ceremony_id IS NULL AND num_nulls(factor_epoch, revocation_epoch) = 2
            AND authority_id IS NULL AND authorization_id IS NULL AND authorization_revision IS NULL
            AND backend_client_id IS NULL AND generation = 0 AND subject_token_id IS NULL)
    ),
    CONSTRAINT chk_oauth_families_state CHECK (state IN ('OPEN', 'CLOSED')),
    CONSTRAINT chk_oauth_families_closed CHECK (
        (state = 'OPEN' AND closed_at IS NULL AND close_cause IS NULL)
        OR (state = 'CLOSED' AND closed_at IS NOT NULL AND close_cause IN (
            'token_revoked', 'code_replayed', 'factor_changed', 'member_withdrawal', 'action_withdrawal',
            'sign_in_closed', 'expired'))
    ),
    CONSTRAINT chk_oauth_families_revisions CHECK (
        revision >= 1 AND (factor_epoch IS NULL OR factor_epoch >= 1) AND (revocation_epoch IS NULL OR revocation_epoch >= 0)
        AND (authorization_revision IS NULL OR authorization_revision >= 1)
    ),
    CONSTRAINT chk_oauth_families_expiry CHECK (expires_at > created_at)
);

CREATE INDEX idx_oauth_families_client ON public.oauth_families (client_id, state);
CREATE INDEX idx_oauth_families_subject ON public.oauth_families (subject_user_id, factor_epoch, state);
CREATE INDEX idx_oauth_families_ceremony
    ON public.oauth_families (ceremony_id, state) WHERE ceremony_id IS NOT NULL;
CREATE INDEX idx_oauth_families_authority
    ON public.oauth_families (authority_id, state) WHERE authority_id IS NOT NULL;
CREATE INDEX idx_oauth_families_backend
    ON public.oauth_families (backend_client_id, state) WHERE backend_client_id IS NOT NULL;

CREATE TABLE public.oauth_codes (
    id                  UUID        NOT NULL,
    code_digest         BYTEA       NOT NULL,
    purpose             TEXT        NOT NULL,
    attempt_id          UUID        NULL,
    client_id           UUID        NOT NULL,
    client_incarnation  BIGINT      NOT NULL,
    resource            TEXT        NOT NULL,
    redirect_uri        TEXT        NOT NULL,
    code_challenge      TEXT        NOT NULL,
    provider_id         UUID        NOT NULL,
    entry_id            UUID        NOT NULL,
    member_id           UUID        NOT NULL,
    ceremony_id         UUID        NOT NULL,
    factor_epoch        INTEGER     NULL,
    revocation_epoch    INTEGER     NULL,
    workspace_id        UUID        NOT NULL,
    admission_id        UUID        NOT NULL,
    -- Pickup codes only: the confirmation whose generation the redemption advances.
    family_id           UUID        NULL,
    pins_json           JSONB       NOT NULL,
    authorization_epoch BIGINT      NOT NULL,
    state               TEXT        NOT NULL DEFAULT 'ISSUED',
    minted_family_id    UUID        NULL,
    revision            BIGINT      NOT NULL DEFAULT 1,
    created_at          TIMESTAMPTZ NOT NULL,
    expires_at          TIMESTAMPTZ NOT NULL,
    consumed_at         TIMESTAMPTZ NULL,

    CONSTRAINT pk_oauth_codes PRIMARY KEY (id),
    CONSTRAINT uq_oauth_codes_digest UNIQUE (code_digest),
    CONSTRAINT uq_oauth_codes_minted_family UNIQUE (minted_family_id),
    CONSTRAINT fk_oauth_codes_attempt FOREIGN KEY (attempt_id)
        REFERENCES public.oauth_attempts (id) ON DELETE SET NULL,
    CONSTRAINT fk_oauth_codes_client FOREIGN KEY (client_id)
        REFERENCES public.oauth_system_clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_codes_provider FOREIGN KEY (provider_id)
        REFERENCES public.auth_providers (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_codes_entry FOREIGN KEY (entry_id)
        REFERENCES public.auth_system_entries (entry_id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_codes_member FOREIGN KEY (member_id)
        REFERENCES public.users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_codes_ceremony FOREIGN KEY (ceremony_id)
        REFERENCES public.oauth_system_ceremonies (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_codes_admission FOREIGN KEY (admission_id)
        REFERENCES public.oauth_system_admissions (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_codes_family FOREIGN KEY (family_id)
        REFERENCES public.oauth_families (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_codes_minted_family FOREIGN KEY (minted_family_id)
        REFERENCES public.oauth_families (id) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_codes_purpose CHECK (
        (purpose = 'ordinary' AND family_id IS NULL)
        OR (purpose = 'system_delegation_pickup' AND family_id IS NOT NULL AND minted_family_id IS NULL)
    ),
    CONSTRAINT chk_oauth_codes_digest CHECK (octet_length(code_digest) = 32),
    CONSTRAINT chk_oauth_codes_request CHECK (
        char_length(resource) <= 512 AND char_length(redirect_uri) <= 1024 AND redirect_uri ~ '^https://[^\s#*]+$'
        AND code_challenge ~ '^[A-Za-z0-9_-]{43}$'
    ),
    CONSTRAINT chk_oauth_codes_pins CHECK (
        jsonb_typeof(pins_json) = 'object' AND octet_length(pins_json::text) <= 65536
    ),
    -- One child per code: an ordinary code that was consumed names the family it minted.
    CONSTRAINT chk_oauth_codes_state CHECK (
        (state = 'ISSUED' AND consumed_at IS NULL AND minted_family_id IS NULL)
        OR (state = 'CONSUMED' AND consumed_at IS NOT NULL AND (purpose <> 'ordinary' OR minted_family_id IS NOT NULL))
        OR (state = 'CLOSED' AND consumed_at IS NOT NULL AND minted_family_id IS NULL)
    ),
    CONSTRAINT chk_oauth_codes_account CHECK (
        num_nulls(factor_epoch, revocation_epoch) = 1
        AND (factor_epoch IS NULL OR factor_epoch >= 1) AND (revocation_epoch IS NULL OR revocation_epoch >= 0)
    ),
    CONSTRAINT chk_oauth_codes_revisions CHECK (
        client_incarnation >= 1 AND authorization_epoch >= 1 AND revision >= 1
    ),
    CONSTRAINT chk_oauth_codes_expiry CHECK (
        expires_at > created_at AND expires_at <= created_at + INTERVAL '10 minutes'
    )
);

CREATE INDEX idx_oauth_codes_expiry ON public.oauth_codes (expires_at, id);
CREATE INDEX idx_oauth_codes_client ON public.oauth_codes (client_id, state);
CREATE INDEX idx_oauth_codes_ceremony ON public.oauth_codes (ceremony_id, state);
CREATE INDEX idx_oauth_codes_member ON public.oauth_codes (member_id, factor_epoch, state);
CREATE INDEX idx_oauth_codes_attempt ON public.oauth_codes (attempt_id) WHERE attempt_id IS NOT NULL;
CREATE INDEX idx_oauth_codes_family ON public.oauth_codes (family_id) WHERE family_id IS NOT NULL;

-- The primary lineage of every issued System token, keyed by its jti. The token carries claims; authority is here.
CREATE TABLE public.oauth_grants (
    id                  UUID        NOT NULL,
    grant_type          TEXT        NOT NULL,
    family_id           UUID        NOT NULL,
    code_id             UUID        NULL,
    parent_grant_id     UUID        NULL,
    client_id           UUID        NOT NULL,
    client_incarnation  BIGINT      NOT NULL,
    owner_user_id       UUID        NOT NULL,
    owner_epoch         BIGINT      NOT NULL,
    subject_user_id     UUID        NOT NULL,
    principal_type      TEXT        NOT NULL,
    audience            TEXT        NOT NULL,
    scope               TEXT        NOT NULL,
    workspace_id        UUID        NULL,
    role                TEXT        NULL,
    admission_id        UUID        NOT NULL,
    admission_revision  BIGINT      NOT NULL,
    ceremony_id         UUID        NULL,
    factor_epoch        INTEGER     NULL,
    revocation_epoch    INTEGER     NULL,
    entry_id            UUID        NULL,
    provider_id         UUID        NULL,
    client_kid          TEXT        NULL,
    signing_key_id      UUID        NOT NULL,
    generation          BIGINT      NULL,
    -- The immutable snapshot of every eligible action, its revision and its deadline, and the full dependency pins.
    pins_json           JSONB       NOT NULL,
    authorization_epoch BIGINT      NOT NULL,
    state               TEXT        NOT NULL DEFAULT 'ACTIVE',
    revision            BIGINT      NOT NULL DEFAULT 1,
    issued_at           TIMESTAMPTZ NOT NULL,
    expires_at          TIMESTAMPTZ NOT NULL,
    revoked_at          TIMESTAMPTZ NULL,

    CONSTRAINT pk_oauth_grants PRIMARY KEY (id),
    CONSTRAINT uq_oauth_grants_code UNIQUE (code_id),
    CONSTRAINT fk_oauth_grants_family FOREIGN KEY (family_id)
        REFERENCES public.oauth_families (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_grants_code FOREIGN KEY (code_id)
        REFERENCES public.oauth_codes (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_grants_parent FOREIGN KEY (parent_grant_id)
        REFERENCES public.oauth_grants (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_grants_client FOREIGN KEY (client_id)
        REFERENCES public.oauth_system_clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_grants_owner FOREIGN KEY (owner_user_id)
        REFERENCES public.users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_grants_subject FOREIGN KEY (subject_user_id, principal_type)
        REFERENCES public.users (id, kind) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_grants_workspace FOREIGN KEY (workspace_id)
        REFERENCES public.workspaces (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_grants_admission FOREIGN KEY (admission_id)
        REFERENCES public.oauth_system_admissions (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_grants_ceremony FOREIGN KEY (ceremony_id)
        REFERENCES public.oauth_system_ceremonies (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_grants_entry FOREIGN KEY (entry_id)
        REFERENCES public.auth_system_entries (entry_id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_grants_provider FOREIGN KEY (provider_id)
        REFERENCES public.auth_providers (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_grants_signing_key FOREIGN KEY (signing_key_id)
        REFERENCES public.oauth_signing_keys (id) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_grants_type CHECK (
        (grant_type IN ('authorization_code', 'delegation_subject')
            AND code_id IS NOT NULL AND parent_grant_id IS NULL AND principal_type = 'human'
            AND ceremony_id IS NOT NULL AND num_nulls(factor_epoch, revocation_epoch) = 1 AND entry_id IS NOT NULL
            AND provider_id IS NOT NULL AND client_kid IS NULL
            AND (grant_type = 'delegation_subject') = (generation IS NOT NULL))
        OR (grant_type = 'token_exchange'
            AND code_id IS NULL AND parent_grant_id IS NOT NULL AND principal_type = 'human'
            AND ceremony_id IS NOT NULL AND num_nulls(factor_epoch, revocation_epoch) = 1 AND entry_id IS NOT NULL
            AND provider_id IS NOT NULL AND client_kid IS NOT NULL AND generation IS NOT NULL)
        OR (grant_type = 'client_credentials'
            AND code_id IS NULL AND parent_grant_id IS NULL AND principal_type = 'service'
            AND ceremony_id IS NULL AND num_nulls(factor_epoch, revocation_epoch) = 2 AND entry_id IS NULL
            AND provider_id IS NULL AND client_kid IS NOT NULL AND generation IS NULL)
    ),
    CONSTRAINT chk_oauth_grants_scope CHECK (
        (scope = 'workspace' AND workspace_id IS NOT NULL
            AND role IN ('viewer', 'author', 'promoter', 'workspace_admin'))
        OR (scope = 'system' AND workspace_id IS NULL AND role IS NULL AND principal_type = 'service')
    ),
    CONSTRAINT chk_oauth_grants_audience CHECK (
        char_length(audience) <= 512 AND audience ~ '^https://[^\s#?*]+$'
    ),
    CONSTRAINT chk_oauth_grants_kid CHECK (client_kid IS NULL OR char_length(client_kid) BETWEEN 1 AND 128),
    CONSTRAINT chk_oauth_grants_pins CHECK (
        jsonb_typeof(pins_json) = 'object' AND octet_length(pins_json::text) <= 65536
    ),
    CONSTRAINT chk_oauth_grants_state CHECK (
        (state = 'ACTIVE' AND revoked_at IS NULL) OR (state = 'REVOKED' AND revoked_at IS NOT NULL)
    ),
    CONSTRAINT chk_oauth_grants_revisions CHECK (
        client_incarnation >= 1 AND owner_epoch >= 1 AND admission_revision >= 1 AND authorization_epoch >= 1
        AND revision >= 1 AND (factor_epoch IS NULL OR factor_epoch >= 1)
        AND (revocation_epoch IS NULL OR revocation_epoch >= 0) AND (generation IS NULL OR generation >= 1)
    ),
    CONSTRAINT chk_oauth_grants_expiry CHECK (
        expires_at > issued_at AND expires_at <= issued_at + INTERVAL '15 minutes'
    )
);

CREATE INDEX idx_oauth_grants_family ON public.oauth_grants (family_id, state);
CREATE INDEX idx_oauth_grants_client ON public.oauth_grants (client_id, client_kid, state);
CREATE INDEX idx_oauth_grants_subject ON public.oauth_grants (subject_user_id, factor_epoch, state);
CREATE INDEX idx_oauth_grants_signing_key ON public.oauth_grants (signing_key_id, state);
CREATE INDEX idx_oauth_grants_parent ON public.oauth_grants (parent_grant_id) WHERE parent_grant_id IS NOT NULL;
CREATE INDEX idx_oauth_grants_ceremony ON public.oauth_grants (ceremony_id, state) WHERE ceremony_id IS NOT NULL;
CREATE INDEX idx_oauth_grants_expiry ON public.oauth_grants (expires_at, id);

-- The originating authorities an ordinary or delegated grant exercises.
CREATE TABLE public.oauth_grant_authorities (
    grant_id           UUID   NOT NULL,
    authority_id       UUID   NOT NULL,
    authority_revision BIGINT NOT NULL,

    CONSTRAINT pk_oauth_grant_authorities PRIMARY KEY (grant_id, authority_id),
    CONSTRAINT fk_oauth_grant_authorities_grant FOREIGN KEY (grant_id)
        REFERENCES public.oauth_grants (id) ON DELETE CASCADE,
    CONSTRAINT fk_oauth_grant_authorities_authority FOREIGN KEY (authority_id)
        REFERENCES public.oauth_system_origin_authorities (id) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_grant_authorities_revision CHECK (authority_revision >= 1)
);

CREATE INDEX idx_oauth_grant_authorities_authority
    ON public.oauth_grant_authorities (authority_id, grant_id);

-- One use per (client, jti) of a client assertion, kept until the assertion itself has expired.
CREATE TABLE public.oauth_assertion_ids (
    client_id   UUID        NOT NULL,
    jti_digest  BYTEA       NOT NULL,
    consumed_at TIMESTAMPTZ NOT NULL,
    expires_at  TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_oauth_assertion_ids PRIMARY KEY (client_id, jti_digest),
    CONSTRAINT fk_oauth_assertion_ids_client FOREIGN KEY (client_id)
        REFERENCES public.oauth_system_clients (id) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_assertion_ids_digest CHECK (octet_length(jti_digest) = 32),
    CONSTRAINT chk_oauth_assertion_ids_expiry CHECK (expires_at > consumed_at)
);

CREATE INDEX idx_oauth_assertion_ids_expiry ON public.oauth_assertion_ids (expires_at);

-- ---------------------------------------------------------------------------
-- 5. Closure receipts and issuer key commands
-- ---------------------------------------------------------------------------

-- One durable closure per verified trigger. The receipt names the real origin; the transitions name the executor.
CREATE TABLE public.oauth_revocations (
    id                   UUID        NOT NULL,
    trigger_kind         TEXT        NOT NULL,
    command_key          BYTEA       NOT NULL,
    command_digest       BYTEA       NOT NULL,
    origin_kind          TEXT        NOT NULL,
    origin_client_id     UUID        NULL,
    origin_operator_ref  TEXT        NULL,
    subject_user_id      UUID        NULL,
    retired_factor_epoch INTEGER     NULL,
    ceremony_id          UUID        NULL,
    authority_id         UUID        NULL,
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

    CONSTRAINT pk_oauth_revocations PRIMARY KEY (id),
    CONSTRAINT uq_oauth_revocations_command UNIQUE (command_key),
    CONSTRAINT fk_oauth_revocations_client FOREIGN KEY (origin_client_id)
        REFERENCES public.oauth_system_clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_revocations_subject FOREIGN KEY (subject_user_id)
        REFERENCES public.users (id) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_revocations_digests CHECK (
        octet_length(command_key) = 32 AND octet_length(command_digest) = 32
    ),
    CONSTRAINT chk_oauth_revocations_trigger CHECK (
        (trigger_kind IN ('token_revoke', 'code_replay') AND origin_kind = 'client'
            AND origin_client_id IS NOT NULL AND subject_user_id IS NOT NULL
            AND retired_factor_epoch IS NULL AND ceremony_id IS NULL AND authority_id IS NULL
            AND origin_operator_ref IS NULL)
        OR (trigger_kind = 'factor_reset' AND origin_kind IN ('member', 'administrator', 'host')
            AND origin_client_id IS NULL AND subject_user_id IS NOT NULL AND retired_factor_epoch IS NOT NULL
            AND ceremony_id IS NULL AND authority_id IS NULL)
        OR (trigger_kind = 'signing_key_retirement' AND origin_kind = 'host'
            AND origin_client_id IS NULL AND subject_user_id IS NULL AND retired_factor_epoch IS NULL
            AND ceremony_id IS NULL AND authority_id IS NULL AND origin_operator_ref IS NOT NULL)
        OR (trigger_kind = 'consent_withdrawal' AND origin_kind = 'member'
            AND origin_client_id IS NULL AND subject_user_id IS NOT NULL AND retired_factor_epoch IS NULL
            AND ceremony_id IS NULL AND authority_id IS NULL AND origin_operator_ref IS NULL)
        OR (trigger_kind = 'action_withdrawal' AND origin_kind = 'member'
            AND origin_client_id IS NULL AND subject_user_id IS NOT NULL AND retired_factor_epoch IS NULL
            AND ceremony_id IS NULL AND authority_id IS NOT NULL AND origin_operator_ref IS NULL)
        OR (trigger_kind = 'sign_in_closure' AND origin_kind = 'member'
            AND origin_client_id IS NULL AND subject_user_id IS NOT NULL AND retired_factor_epoch IS NULL
            AND ceremony_id IS NOT NULL AND authority_id IS NULL AND origin_operator_ref IS NULL)
    ),
    CONSTRAINT chk_oauth_revocations_text CHECK (
        btrim(correlation_id) <> '' AND char_length(correlation_id) <= 128
        AND (origin_operator_ref IS NULL
            OR (btrim(origin_operator_ref) <> '' AND char_length(origin_operator_ref) <= 256))
    ),
    CONSTRAINT chk_oauth_revocations_state CHECK (
        (state = 'PENDING' AND settled_at IS NULL)
        OR (state = 'SETTLED' AND settled_at IS NOT NULL AND lease_id IS NULL AND sealed_at IS NOT NULL)
        OR (state = 'CONFLICT' AND settled_at IS NOT NULL AND lease_id IS NULL)
    ),
    CONSTRAINT chk_oauth_revocations_lease CHECK ((lease_id IS NULL) = (lease_until IS NULL)),
    CONSTRAINT chk_oauth_revocations_attempts CHECK (attempts BETWEEN 0 AND 1000000)
);

CREATE INDEX idx_oauth_revocations_due
    ON public.oauth_revocations (next_attempt_at, id) WHERE state = 'PENDING';
CREATE INDEX idx_oauth_revocations_subject
    ON public.oauth_revocations (subject_user_id) WHERE subject_user_id IS NOT NULL;
CREATE INDEX idx_oauth_revocations_ceremony
    ON public.oauth_revocations (ceremony_id) WHERE ceremony_id IS NOT NULL;

-- The exact targets a receipt pinned; each is closed by one oauth_internal transition.
CREATE TABLE public.oauth_revocation_targets (
    revocation_id   UUID        NOT NULL,
    target_kind     TEXT        NOT NULL,
    target_id       TEXT        NOT NULL,
    target_revision BIGINT      NOT NULL,
    transition_id   UUID        NULL,
    settled_at      TIMESTAMPTZ NULL,

    CONSTRAINT pk_oauth_revocation_targets PRIMARY KEY (revocation_id, target_kind, target_id),
    CONSTRAINT uq_oauth_revocation_targets_transition UNIQUE (transition_id),
    CONSTRAINT fk_oauth_revocation_targets_revocation FOREIGN KEY (revocation_id)
        REFERENCES public.oauth_revocations (id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_revocation_targets_transition FOREIGN KEY (transition_id)
        REFERENCES public.write_transitions (transition_id) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_revocation_targets_kind CHECK (
        target_kind IN ('code_child', 'consent', 'service', 'origin_authority', 'signing_key')
    ),
    CONSTRAINT chk_oauth_revocation_targets_id CHECK (btrim(target_id) <> '' AND char_length(target_id) <= 256),
    CONSTRAINT chk_oauth_revocation_targets_revision CHECK (target_revision >= 1),
    CONSTRAINT chk_oauth_revocation_targets_settled CHECK (settled_at IS NULL OR transition_id IS NOT NULL)
);

CREATE INDEX idx_oauth_revocation_targets_target
    ON public.oauth_revocation_targets (target_kind, target_id);

-- One accepted host command for one issuer signing key. The acceptance is the authority; its proof is never extended.
CREATE TABLE public.oauth_issuer_key_commands (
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

    CONSTRAINT pk_oauth_issuer_key_commands PRIMARY KEY (command_id),
    CONSTRAINT uq_oauth_issuer_key_commands_revocation UNIQUE (revocation_id),
    CONSTRAINT fk_oauth_issuer_key_commands_target FOREIGN KEY (target_kid)
        REFERENCES public.oauth_signing_keys (kid) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_issuer_key_commands_replacement FOREIGN KEY (replacement_kid)
        REFERENCES public.oauth_signing_keys (kid) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_issuer_key_commands_revocation FOREIGN KEY (revocation_id)
        REFERENCES public.oauth_revocations (id) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_issuer_key_commands_digests CHECK (
        octet_length(command_digest) = 32 AND octet_length(evidence_digest) = 32
    ),
    CONSTRAINT chk_oauth_issuer_key_commands_action CHECK (action IN ('rotate', 'revoke')),
    CONSTRAINT chk_oauth_issuer_key_commands_type CHECK (jwt_type = 'dp-system+jwt'),
    CONSTRAINT chk_oauth_issuer_key_commands_text CHECK (
        reason_code ~ '^[a-z][a-z0-9_]{0,63}$'
        AND btrim(operator_ref) <> '' AND char_length(operator_ref) <= 256
        AND btrim(correlation_id) <> '' AND char_length(correlation_id) <= 128
        AND (outcome_reason IS NULL OR outcome_reason ~ '^[a-z][a-z0-9_]{0,63}$')
    ),
    CONSTRAINT chk_oauth_issuer_key_commands_evidence CHECK (
        evidence_valid_from < evidence_valid_until
        AND accepted_at >= evidence_valid_from AND accepted_at < evidence_valid_until
    ),
    CONSTRAINT chk_oauth_issuer_key_commands_state CHECK (
        (state = 'PENDING' AND completed_at IS NULL)
        OR (state = 'APPLIED' AND completed_at IS NOT NULL AND progress = 'KEY_APPLIED' AND result_key_revision IS NOT NULL)
        OR (state = 'CONFLICT' AND completed_at IS NOT NULL AND outcome_reason IS NOT NULL)
    ),
    CONSTRAINT chk_oauth_issuer_key_commands_progress CHECK (
        progress IN ('ACCEPTED', 'REPLACEMENT_DUE', 'KEY_APPLIED')
        AND (progress = 'ACCEPTED' OR result_key_revision IS NOT NULL)
    ),
    CONSTRAINT chk_oauth_issuer_key_commands_revisions CHECK (
        expected_key_revision >= 1 AND (result_key_revision IS NULL OR result_key_revision >= 1)
    )
);

CREATE INDEX idx_oauth_issuer_key_commands_pending
    ON public.oauth_issuer_key_commands (accepted_at, command_id) WHERE state = 'PENDING';

-- The original grant an admitted write was presented under; a later disclosure is judged against it as well.
CREATE TABLE public.oauth_write_provenance (
    decision_id UUID        NOT NULL,
    grant_id    UUID        NOT NULL,
    pins_digest BYTEA       NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),

    CONSTRAINT pk_oauth_write_provenance PRIMARY KEY (decision_id),
    CONSTRAINT fk_oauth_write_provenance_decision FOREIGN KEY (decision_id)
        REFERENCES public.write_admissions (decision_id) ON DELETE RESTRICT,
    CONSTRAINT fk_oauth_write_provenance_grant FOREIGN KEY (grant_id)
        REFERENCES public.oauth_grants (id) ON DELETE RESTRICT,
    CONSTRAINT chk_oauth_write_provenance_digest CHECK (octet_length(pins_digest) = 32)
);

CREATE INDEX idx_oauth_write_provenance_grant ON public.oauth_write_provenance (grant_id);

-- ---------------------------------------------------------------------------
-- 6. The stored-only oauth_internal proof of write_transitions
-- ---------------------------------------------------------------------------

ALTER TABLE public.write_transitions
    ALTER COLUMN proof_digest DROP NOT NULL,
    ALTER COLUMN proof_expires_at DROP NOT NULL,
    DROP CONSTRAINT chk_write_transitions_digest_len,
    DROP CONSTRAINT chk_write_transitions_proof_kind,
    DROP CONSTRAINT chk_write_transitions_proof_expiry;

ALTER TABLE public.write_transitions
    ADD CONSTRAINT chk_write_transitions_digest_len
        CHECK (
            octet_length(command_id) = 32
            AND octet_length(command_digest) = 32
            AND octet_length(original_proof_digest) = 32
            AND ((proof_kind = 'oauth_internal' AND proof_digest IS NULL)
                OR (proof_kind <> 'oauth_internal' AND proof_digest IS NOT NULL AND octet_length(proof_digest) = 32))
        ),
    ADD CONSTRAINT chk_write_transitions_proof_kind
        CHECK (
            (proof_kind = 'browser'
                AND action IN ('context.select', 'acting.start', 'acting.end', 'session.logout')
                AND sid IS NOT NULL AND caller_kind IN ('human', 'delegated'))
            OR (proof_kind = 'admin'
                AND action IN ('grant.remove', 'authority.invalidate', 'access.reduce')
                AND caller_kind = 'human')
            -- The OAuth closure executor of one side, closing exactly one fact of that side: a family, a System originating
            -- action or an issuer signing key. The target names the fact, and the authority is the one built from its id.
            OR (proof_kind = 'oauth_internal'
                AND caller_kind = 'maintenance' AND actor_id IS NULL AND sid IS NULL
                AND caller_id = subject_id AND client_id = caller_id
                AND tenant_id IS NULL AND workspace_id IS NULL
                AND authority_namespace IS NOT NULL AND authority_kind IS NOT NULL AND authority_id IS NOT NULL
                AND authority_namespace = namespace
                AND ((namespace = 'system' AND scope = 'system' AND caller_id = 'oauth-closure-system')
                    OR (namespace = 'business' AND scope = 'business' AND caller_id = 'oauth-closure-business'))
                AND ((action = 'grant.remove' AND authority_kind = 'grant'
                        AND ((target_ref ~ '^oauth:code_child:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                            AND authority_id = 'oauth-family:' || right(target_ref, 36))
                        OR (target_ref ~ '^oauth:consent:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                            AND authority_id = 'oauth-consent:' || right(target_ref, 36))
                        OR (target_ref ~ '^oauth:service:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                            AND authority_id = 'oauth-service:' || right(target_ref, 36))
                        OR (namespace = 'system'
                            AND target_ref ~ '^oauth:origin_authority:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                            AND authority_id = 'oauth-action:' || right(target_ref, 36))))
                    OR (action = 'authority.invalidate' AND authority_kind = 'binding'
                        AND ((namespace = 'system'
                            AND target_ref ~ '^oauth:signing_key:system-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                            AND authority_id = '18:issuer-signing-key|13:dp-system+jwt|43:system-' || right(target_ref, 36))
                        OR (namespace = 'business'
                            AND target_ref ~ '^oauth:signing_key:business-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                            AND authority_id = '18:issuer-signing-key|15:dp-business+jwt|45:business-' || right(target_ref, 36))))))
        ),
    ADD CONSTRAINT chk_write_transitions_proof_expiry
        CHECK (
            (proof_kind = 'oauth_internal' AND proof_expires_at IS NULL)
            OR (proof_kind <> 'oauth_internal' AND proof_expires_at IS NOT NULL
                AND proof_expires_at > created_at AND proof_expires_at <= created_at + INTERVAL '5 minutes')
        );

-- ---------------------------------------------------------------------------
-- 7. Least-privilege grants for the runtime login (#1236, V70)
-- ---------------------------------------------------------------------------

REVOKE ALL ON TABLE
    public.oauth_system_clients,
    public.oauth_system_services,
    public.oauth_system_service_keys,
    public.oauth_system_delegation_keys,
    public.oauth_system_admissions,
    public.oauth_system_ceremonies,
    public.oauth_system_origin_authorities,
    public.oauth_signing_keys,
    public.oauth_attempts,
    public.oauth_families,
    public.oauth_codes,
    public.oauth_grants,
    public.oauth_grant_authorities,
    public.oauth_assertion_ids,
    public.oauth_revocations,
    public.oauth_revocation_targets,
    public.oauth_issuer_key_commands,
    public.oauth_write_provenance
FROM PUBLIC, "${runtimeRole}";

-- Registrations, keys, receipts and provenance are never physically deleted.
GRANT SELECT, INSERT, UPDATE ON TABLE
    public.oauth_system_clients,
    public.oauth_system_services,
    public.oauth_system_service_keys,
    public.oauth_system_delegation_keys,
    public.oauth_system_admissions,
    public.oauth_signing_keys,
    public.oauth_revocations,
    public.oauth_revocation_targets,
    public.oauth_issuer_key_commands
TO "${runtimeRole}";

GRANT SELECT, INSERT ON TABLE public.oauth_write_provenance TO "${runtimeRole}";

-- The retention step removes expired protocol evidence that nothing still references.
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
    public.oauth_system_ceremonies,
    public.oauth_system_origin_authorities,
    public.oauth_attempts,
    public.oauth_families,
    public.oauth_codes,
    public.oauth_grants,
    public.oauth_grant_authorities,
    public.oauth_assertion_ids
TO "${runtimeRole}";
