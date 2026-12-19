-- =============================================================================
-- V77 — Shared identity provider registry, versions, commands and audit
-- (#1293 A01b, metadata-db.md §4.85–§4.89 / §5A / §7.16)
--
-- Environment-local registry tables in `public`, applied on both standalone and
-- Business-enabled installations under V70's privilege split. No triggers, no DDL
-- or foreign keys into `business_auth`, all timestamps TIMESTAMPTZ, JSONB
-- columns carry the `_json` suffix, all constraints and indexes explicitly named.
-- =============================================================================

CREATE TABLE public.auth_registry_state (
    singleton_key         SMALLINT    NOT NULL DEFAULT 1,
    initialized           BOOLEAN     NOT NULL DEFAULT FALSE,
    initialized_at        TIMESTAMPTZ NULL,
    config_import_digest  TEXT        NULL,
    config_drift_detected BOOLEAN     NOT NULL DEFAULT FALSE,
    config_drift_summary  TEXT        NULL,
    registry_revision     BIGINT      NOT NULL DEFAULT 1,
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_auth_registry_state PRIMARY KEY (singleton_key),
    CONSTRAINT chk_auth_registry_state_singleton CHECK (singleton_key = 1),
    CONSTRAINT chk_auth_registry_state_init CHECK (
        (initialized AND initialized_at IS NOT NULL)
        OR (NOT initialized AND initialized_at IS NULL)
    ),
    CONSTRAINT chk_auth_registry_state_digest CHECK (
        config_import_digest IS NULL OR config_import_digest ~ '^[0-9a-f]{64}$'
    ),
    CONSTRAINT chk_auth_registry_state_drift CHECK (
        (config_drift_detected AND config_drift_summary IS NOT NULL AND btrim(config_drift_summary) <> '')
        OR (NOT config_drift_detected AND config_drift_summary IS NULL)
    ),
    CONSTRAINT chk_auth_registry_state_rev CHECK (registry_revision >= 1)
);

INSERT INTO public.auth_registry_state (singleton_key, initialized, registry_revision)
VALUES (1, FALSE, 1);

CREATE TABLE public.auth_providers (
    id                               UUID        NOT NULL,
    registration_id                  TEXT        NOT NULL,
    protocol                         TEXT        NOT NULL,
    state                            TEXT        NOT NULL DEFAULT 'ACTIVE',
    system_enabled                   BOOLEAN     NOT NULL DEFAULT FALSE,
    display_name                     TEXT        NOT NULL,
    issuer_uri                       TEXT        NULL,
    discovery_uri                    TEXT        NULL,
    jwks_uri                         TEXT        NULL,
    authorization_uri                TEXT        NULL,
    token_uri                        TEXT        NULL,
    user_info_uri                    TEXT        NULL,
    user_name_attribute              TEXT        NULL,
    emails_uri                       TEXT        NULL,
    scopes_json                      JSONB       NOT NULL DEFAULT '[]'::jsonb,
    picture_hosts_json               JSONB       NOT NULL DEFAULT '[]'::jsonb,
    trust_email_without_verified_claim BOOLEAN   NOT NULL DEFAULT FALSE,
    approved_redirects_json          JSONB       NOT NULL DEFAULT '[]'::jsonb,
    approved_origins_json            JSONB       NOT NULL DEFAULT '[]'::jsonb,
    callback_uri                     TEXT        NOT NULL,
    client_id                        TEXT        NOT NULL,
    credential_ref                   TEXT        NOT NULL,
    credential_version               INTEGER     NOT NULL DEFAULT 1,
    client_secret_sealed             BYTEA       NULL,
    encryption_key_version           SMALLINT    NULL,
    owner_id                         TEXT        NOT NULL,
    current_version                  BIGINT      NOT NULL DEFAULT 1,
    revision                         BIGINT      NOT NULL DEFAULT 1,
    metadata_expires_at              TIMESTAMPTZ NULL,
    revoked_at                       TIMESTAMPTZ NULL,
    created_at                       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at                       TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_auth_providers PRIMARY KEY (id),
    CONSTRAINT uq_auth_providers_registration_id UNIQUE (registration_id),
    CONSTRAINT uq_auth_providers_id_protocol UNIQUE (id, protocol),
    CONSTRAINT uq_auth_providers_id_issuer UNIQUE (id, issuer_uri),
    CONSTRAINT uq_auth_providers_id_issuer_protocol UNIQUE (id, issuer_uri, protocol),
    CONSTRAINT chk_auth_providers_registration_id CHECK (
        registration_id ~ '^[a-z0-9][a-z0-9._-]{0,63}$'
    ),
    CONSTRAINT chk_auth_providers_protocol CHECK (protocol IN ('oidc', 'oauth2')),
    CONSTRAINT chk_auth_providers_state CHECK (state IN ('ACTIVE', 'DISABLED', 'REVOKED')),
    CONSTRAINT chk_auth_providers_display_name CHECK (
        btrim(display_name) <> '' AND char_length(display_name) <= 256
    ),
    CONSTRAINT chk_auth_providers_callback CHECK (
        btrim(callback_uri) <> '' AND char_length(callback_uri) <= 1024
    ),
    CONSTRAINT chk_auth_providers_client_id CHECK (
        btrim(client_id) <> '' AND char_length(client_id) <= 512
    ),
    CONSTRAINT chk_auth_providers_credential_ref CHECK (
        btrim(credential_ref) <> '' AND char_length(credential_ref) <= 256
    ),
    CONSTRAINT chk_auth_providers_credential_ver CHECK (credential_version >= 1),
    CONSTRAINT chk_auth_providers_owner CHECK (
        btrim(owner_id) <> '' AND char_length(owner_id) <= 256
    ),
    CONSTRAINT chk_auth_providers_versions CHECK (current_version >= 1 AND revision >= 1),
    CONSTRAINT chk_auth_providers_json_arrays CHECK (
        jsonb_typeof(scopes_json) = 'array'
        AND jsonb_typeof(picture_hosts_json) = 'array'
        AND jsonb_typeof(approved_redirects_json) = 'array'
        AND jsonb_typeof(approved_origins_json) = 'array'
    ),
    CONSTRAINT chk_auth_providers_protocol_fields CHECK (
        (
            protocol = 'oidc'
            AND issuer_uri IS NOT NULL AND btrim(issuer_uri) <> '' AND char_length(issuer_uri) <= 512
            AND discovery_uri IS NOT NULL AND btrim(discovery_uri) <> '' AND char_length(discovery_uri) <= 1024
            AND jwks_uri IS NOT NULL AND btrim(jwks_uri) <> '' AND char_length(jwks_uri) <= 1024
            AND emails_uri IS NULL
        )
        OR (
            protocol = 'oauth2'
            AND issuer_uri IS NULL
            AND discovery_uri IS NULL
            AND jwks_uri IS NULL
            AND authorization_uri IS NOT NULL AND btrim(authorization_uri) <> '' AND char_length(authorization_uri) <= 1024
            AND token_uri IS NOT NULL AND btrim(token_uri) <> '' AND char_length(token_uri) <= 1024
            AND user_info_uri IS NOT NULL AND btrim(user_info_uri) <> '' AND char_length(user_info_uri) <= 1024
            AND user_name_attribute IS NOT NULL AND btrim(user_name_attribute) <> '' AND char_length(user_name_attribute) <= 128
            AND jsonb_array_length(scopes_json) > 0
        )
    ),
    CONSTRAINT chk_auth_providers_secret_seal CHECK (
        (client_secret_sealed IS NULL AND encryption_key_version IS NULL)
        OR (
            client_secret_sealed IS NOT NULL
            AND octet_length(client_secret_sealed) > 0
            AND encryption_key_version IS NOT NULL
            AND encryption_key_version BETWEEN 1 AND 255
        )
    ),
    CONSTRAINT chk_auth_providers_revoked CHECK (
        (state = 'REVOKED' AND revoked_at IS NOT NULL AND NOT system_enabled)
        OR (state <> 'REVOKED' AND revoked_at IS NULL)
    )
);

CREATE UNIQUE INDEX uq_auth_providers_oidc_issuer
    ON public.auth_providers (issuer_uri)
    WHERE issuer_uri IS NOT NULL;

CREATE INDEX idx_auth_providers_state
    ON public.auth_providers (state);

CREATE INDEX idx_auth_providers_system_enabled
    ON public.auth_providers (system_enabled, state);

CREATE TABLE public.auth_provider_versions (
    provider_id     UUID        NOT NULL,
    revision        BIGINT      NOT NULL,
    metadata_digest TEXT        NOT NULL,
    metadata_json   JSONB       NOT NULL,
    jwks_digest     TEXT        NULL,
    validated_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at      TIMESTAMPTZ NULL,

    CONSTRAINT pk_auth_provider_versions PRIMARY KEY (provider_id, revision),
    CONSTRAINT fk_auth_provider_versions_provider FOREIGN KEY (provider_id)
        REFERENCES public.auth_providers (id) ON DELETE RESTRICT,
    CONSTRAINT chk_auth_provider_versions_rev CHECK (revision >= 1),
    CONSTRAINT chk_auth_provider_versions_digest CHECK (metadata_digest ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_auth_provider_versions_jwks CHECK (
        jwks_digest IS NULL OR jwks_digest ~ '^[0-9a-f]{64}$'
    ),
    CONSTRAINT chk_auth_provider_versions_meta CHECK (jsonb_typeof(metadata_json) = 'object'),
    CONSTRAINT chk_auth_provider_versions_expiry CHECK (expires_at IS NULL OR expires_at > validated_at)
);

CREATE TABLE public.auth_registry_commands (
    id                   UUID        NOT NULL,
    command_identity_key TEXT        NOT NULL,
    actor_user_id        UUID        NOT NULL,
    command_kind         TEXT        NOT NULL,
    request_digest       TEXT        NOT NULL,
    state                TEXT        NOT NULL,
    transition_id        UUID        NULL,
    result_ref           TEXT        NULL,
    result_revision      BIGINT      NULL,
    correlation_id       UUID        NOT NULL,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_auth_registry_commands PRIMARY KEY (id),
    CONSTRAINT uq_auth_registry_commands_key UNIQUE (command_identity_key),
    CONSTRAINT fk_auth_registry_commands_actor FOREIGN KEY (actor_user_id)
        REFERENCES public.users (id) ON DELETE RESTRICT,
    CONSTRAINT chk_auth_registry_commands_key CHECK (command_identity_key ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_auth_registry_commands_kind CHECK (
        btrim(command_kind) <> '' AND char_length(command_kind) <= 128
    ),
    CONSTRAINT chk_auth_registry_commands_digest CHECK (request_digest ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_auth_registry_commands_state CHECK (state IN ('PENDING', 'APPLIED', 'REJECTED')),
    CONSTRAINT chk_auth_registry_commands_rev CHECK (result_revision IS NULL OR result_revision >= 1)
);

CREATE INDEX idx_auth_registry_commands_actor
    ON public.auth_registry_commands (actor_user_id, created_at DESC);

CREATE INDEX idx_auth_registry_commands_transition
    ON public.auth_registry_commands (transition_id)
    WHERE transition_id IS NOT NULL;

CREATE TABLE public.auth_registry_audit (
    id              UUID        NOT NULL,
    correlation_id  UUID        NOT NULL,
    actor_user_id   UUID        NULL,
    provider_id     UUID        NULL,
    action          TEXT        NOT NULL,
    outcome         TEXT        NOT NULL,
    reason_code     TEXT        NOT NULL,
    before_revision BIGINT      NULL,
    after_revision  BIGINT      NULL,
    details_json    JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_auth_registry_audit PRIMARY KEY (id),
    CONSTRAINT fk_auth_registry_audit_actor FOREIGN KEY (actor_user_id)
        REFERENCES public.users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_auth_registry_audit_provider FOREIGN KEY (provider_id)
        REFERENCES public.auth_providers (id) ON DELETE RESTRICT,
    CONSTRAINT chk_auth_registry_audit_action CHECK (
        btrim(action) <> '' AND char_length(action) <= 128
    ),
    CONSTRAINT chk_auth_registry_audit_outcome CHECK (
        outcome IN ('ALLOWED', 'PENDING', 'DENIED', 'CONFLICT', 'REPEATED', 'IMPAIRED')
    ),
    CONSTRAINT chk_auth_registry_audit_reason CHECK (
        btrim(reason_code) <> '' AND char_length(reason_code) <= 128
    ),
    CONSTRAINT chk_auth_registry_audit_details CHECK (jsonb_typeof(details_json) = 'object')
);

CREATE INDEX idx_auth_registry_audit_created
    ON public.auth_registry_audit (created_at DESC, id);

CREATE INDEX idx_auth_registry_audit_provider
    ON public.auth_registry_audit (provider_id)
    WHERE provider_id IS NOT NULL;

CREATE INDEX idx_auth_registry_audit_correlation
    ON public.auth_registry_audit (correlation_id);

-- The provider pin of a sign-in travels through MFA on its challenge row (#1293 round 5, R5-D3): both columns are
-- null for a local password challenge, both set for a provider challenge. No foreign key and no index; the challenge
-- is short-lived and the completion reads the provider row by this id under a share lock.
ALTER TABLE public.member_mfa_challenges
    ADD COLUMN provider_id       UUID   NULL,
    ADD COLUMN provider_revision BIGINT NULL,
    ADD CONSTRAINT chk_member_mfa_challenges_provider_pin CHECK (
        (provider_id IS NULL AND provider_revision IS NULL)
        OR (provider_id IS NOT NULL AND provider_revision IS NOT NULL AND provider_revision >= 1)
    );

-- Explicit least-privilege DML grants for the runtime login (#1236, V70).
REVOKE ALL ON TABLE
    public.auth_registry_state,
    public.auth_providers,
    public.auth_provider_versions,
    public.auth_registry_commands,
    public.auth_registry_audit
FROM PUBLIC, "${runtimeRole}";

-- No physical delete (#1293 round 2, R2-D10): no DELETE and no TRUNCATE; the audit and version tables are append-only.
GRANT SELECT, INSERT, UPDATE ON TABLE
    public.auth_registry_state,
    public.auth_providers,
    public.auth_registry_commands
TO "${runtimeRole}";

GRANT SELECT, INSERT ON TABLE
    public.auth_provider_versions,
    public.auth_registry_audit
TO "${runtimeRole}";
