-- =============================================================================
-- business_auth V2 — Business provider bindings, OAuth clients, admissions,
-- scopes and service key pins (#1293 A01b, metadata-db.md §4B / §7.16)
--
-- Applied ONLY when datapipelines.business.enabled=true, by the verified
-- migration login, into `business_auth` with its own Flyway history.
-- Reuses V1 conventions: no triggers, TIMESTAMPTZ only, `_json` suffix on
-- JSONB columns, explicitly named constraints and indexes, restrictive FKs,
-- revoked PUBLIC access and runtime DML grants.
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
-- 1. Extend business_auth.clients in place for public/confidential profiles
-- ---------------------------------------------------------------------------

ALTER TABLE business_auth.clients
    ADD COLUMN state                      TEXT        NOT NULL DEFAULT 'ACTIVE',
    ADD COLUMN display_name               TEXT        NOT NULL DEFAULT '',
    ADD COLUMN pkce_method                TEXT        NULL,
    ADD COLUMN token_endpoint_auth_method TEXT        NOT NULL DEFAULT 'none',
    ADD COLUMN browser_origin             TEXT        NULL,
    ADD COLUMN default_audience           TEXT        NULL,
    ADD COLUMN revoked_at                 TIMESTAMPTZ NULL;

UPDATE business_auth.clients
   SET state = CASE WHEN enabled THEN 'ACTIVE' ELSE 'DISABLED' END,
       display_name = code,
       pkce_method = CASE WHEN kind IN ('browser', 'native') THEN 'S256' ELSE NULL END,
       token_endpoint_auth_method = CASE WHEN kind = 'confidential' THEN 'private_key_jwt' ELSE 'none' END;

ALTER TABLE business_auth.clients
    ADD CONSTRAINT chk_business_clients_state CHECK (state IN ('ACTIVE', 'DISABLED', 'REVOKED')),
    ADD CONSTRAINT chk_business_clients_enabled_state CHECK ((state = 'ACTIVE') = enabled),
    ADD CONSTRAINT chk_business_clients_revoked CHECK (
        (state = 'REVOKED' AND revoked_at IS NOT NULL)
        OR (state <> 'REVOKED' AND revoked_at IS NULL)
    ),
    ADD CONSTRAINT chk_business_clients_display_name CHECK (
        btrim(display_name) <> '' AND char_length(display_name) <= 256
    ),
    ADD CONSTRAINT chk_business_clients_default_audience CHECK (
        default_audience IS NULL OR (btrim(default_audience) <> '' AND char_length(default_audience) <= 512)
    ),
    ADD CONSTRAINT chk_business_clients_kind_profile CHECK (
        (
            kind = 'browser'
            AND pkce_method = 'S256'
            AND token_endpoint_auth_method = 'none'
            AND (browser_origin IS NULL OR (btrim(browser_origin) <> '' AND char_length(browser_origin) <= 512))
        )
        OR (
            kind = 'native'
            AND pkce_method = 'S256'
            AND token_endpoint_auth_method = 'none'
            AND browser_origin IS NULL
        )
        OR (
            kind = 'confidential'
            AND pkce_method IS NULL
            AND token_endpoint_auth_method = 'private_key_jwt'
            AND browser_origin IS NULL
        )
    );

-- ---------------------------------------------------------------------------
-- 2. Extend business_auth.client_admissions in place for reversible disablement
-- ---------------------------------------------------------------------------

ALTER TABLE business_auth.client_admissions
    DROP CONSTRAINT chk_business_client_admissions_status;

ALTER TABLE business_auth.client_admissions
    ADD COLUMN revoked_at TIMESTAMPTZ NULL;

UPDATE business_auth.client_admissions
   SET revoked_at = updated_at
 WHERE status = 'REVOKED';

ALTER TABLE business_auth.client_admissions
    ADD CONSTRAINT chk_business_client_admissions_status CHECK (status IN ('ACTIVE', 'DISABLED', 'REVOKED')),
    ADD CONSTRAINT chk_business_client_admissions_revoked CHECK (
        (status = 'REVOKED' AND revoked_at IS NOT NULL)
        OR (status <> 'REVOKED' AND revoked_at IS NULL)
    );

CREATE INDEX idx_business_client_admissions_client_status
    ON business_auth.client_admissions (client_id, status);

-- ---------------------------------------------------------------------------
-- 3. Bind business_auth.identity_links to shared OIDC public.auth_providers
-- ---------------------------------------------------------------------------

ALTER TABLE business_auth.identity_links
    ADD COLUMN provider_id       UUID NULL,
    ADD COLUMN provider_protocol TEXT NOT NULL DEFAULT 'oidc';

DO $backfill$
DECLARE
    ambiguous_count INTEGER;
    unmatched_count INTEGER;
BEGIN
    SELECT COUNT(*)
      INTO ambiguous_count
      FROM business_auth.identity_links l
     WHERE (
         SELECT COUNT(*)
           FROM public.auth_providers p
          WHERE p.protocol = 'oidc'
            AND p.issuer_uri = l.issuer
     ) > 1;

    IF ambiguous_count > 0 THEN
        RAISE EXCEPTION 'business_auth.identity_links backfill stopped: % ambiguous issuer matches', ambiguous_count;
    END IF;

    UPDATE business_auth.identity_links l
       SET provider_id = p.id
      FROM public.auth_providers p
     WHERE p.protocol = 'oidc'
       AND p.issuer_uri = l.issuer;

    SELECT COUNT(*)
      INTO unmatched_count
      FROM business_auth.identity_links
     WHERE provider_id IS NULL;

    IF unmatched_count > 0 THEN
        RAISE EXCEPTION 'business_auth.identity_links backfill stopped: % links have no matching OIDC provider', unmatched_count;
    END IF;
END
$backfill$;

ALTER TABLE business_auth.identity_links
    ALTER COLUMN provider_id SET NOT NULL,
    ADD CONSTRAINT chk_business_identity_links_protocol CHECK (provider_protocol = 'oidc'),
    ADD CONSTRAINT uq_business_identity_links_provider_subject UNIQUE (provider_id, subject),
    ADD CONSTRAINT fk_business_identity_links_provider FOREIGN KEY (provider_id, issuer, provider_protocol)
        REFERENCES public.auth_providers (id, issuer_uri, protocol) ON DELETE RESTRICT;

CREATE INDEX idx_business_identity_links_provider
    ON business_auth.identity_links (provider_id);

-- ---------------------------------------------------------------------------
-- 4. Provider bindings (OIDC-only), redirects, audiences, admission scopes, keys
-- ---------------------------------------------------------------------------

CREATE TABLE business_auth.provider_bindings (
    id                UUID        NOT NULL,
    provider_id       UUID        NOT NULL,
    provider_protocol TEXT        NOT NULL DEFAULT 'oidc',
    client_id         UUID        NOT NULL,
    audience          TEXT        NOT NULL,
    label             TEXT        NOT NULL,
    state             TEXT        NOT NULL DEFAULT 'ACTIVE',
    revision          BIGINT      NOT NULL DEFAULT 1,
    revoked_at        TIMESTAMPTZ NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_business_provider_bindings PRIMARY KEY (id),
    CONSTRAINT uq_business_provider_bindings_tuple UNIQUE (provider_id, client_id, audience),
    CONSTRAINT fk_business_provider_bindings_provider FOREIGN KEY (provider_id, provider_protocol)
        REFERENCES public.auth_providers (id, protocol) ON DELETE RESTRICT,
    CONSTRAINT fk_business_provider_bindings_client FOREIGN KEY (client_id)
        REFERENCES business_auth.clients (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_provider_bindings_protocol CHECK (provider_protocol = 'oidc'),
    CONSTRAINT chk_business_provider_bindings_audience CHECK (
        btrim(audience) <> '' AND char_length(audience) <= 512
    ),
    CONSTRAINT chk_business_provider_bindings_label CHECK (
        btrim(label) <> '' AND char_length(label) <= 256
    ),
    CONSTRAINT chk_business_provider_bindings_state CHECK (state IN ('ACTIVE', 'DISABLED', 'REVOKED')),
    CONSTRAINT chk_business_provider_bindings_revoked CHECK (
        (state = 'REVOKED' AND revoked_at IS NOT NULL)
        OR (state <> 'REVOKED' AND revoked_at IS NULL)
    ),
    CONSTRAINT chk_business_provider_bindings_revision CHECK (revision >= 1)
);

CREATE INDEX idx_business_provider_bindings_client
    ON business_auth.provider_bindings (client_id, state);

CREATE INDEX idx_business_provider_bindings_provider
    ON business_auth.provider_bindings (provider_id, state);

CREATE TABLE business_auth.client_redirects (
    id          UUID        NOT NULL,
    client_id   UUID        NOT NULL,
    client_kind TEXT        NOT NULL,
    exact_uri   TEXT        NOT NULL,
    state       TEXT        NOT NULL DEFAULT 'ACTIVE',
    revision    BIGINT      NOT NULL DEFAULT 1,
    disabled_at TIMESTAMPTZ NULL,
    revoked_at  TIMESTAMPTZ NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_business_client_redirects PRIMARY KEY (id),
    CONSTRAINT uq_business_client_redirects_uri UNIQUE (client_id, exact_uri),
    CONSTRAINT fk_business_client_redirects_client FOREIGN KEY (client_id, client_kind)
        REFERENCES business_auth.clients (id, kind) ON DELETE RESTRICT,
    CONSTRAINT chk_business_client_redirects_kind CHECK (client_kind IN ('browser', 'native')),
    CONSTRAINT chk_business_client_redirects_uri CHECK (
        btrim(exact_uri) <> '' AND char_length(exact_uri) <= 1024
    ),
    CONSTRAINT chk_business_client_redirects_state CHECK (state IN ('ACTIVE', 'DISABLED', 'REVOKED')),
    CONSTRAINT chk_business_client_redirects_ended CHECK (
        (state = 'DISABLED') = (disabled_at IS NOT NULL)
        AND (state = 'REVOKED') = (revoked_at IS NOT NULL)
    ),
    CONSTRAINT chk_business_client_redirects_revision CHECK (revision >= 1)
);

CREATE INDEX idx_business_client_redirects_client_state
    ON business_auth.client_redirects (client_id, state);

CREATE TABLE business_auth.client_audiences (
    id         UUID        NOT NULL,
    client_id  UUID        NOT NULL,
    audience    TEXT        NOT NULL,
    state       TEXT        NOT NULL DEFAULT 'ACTIVE',
    revision    BIGINT      NOT NULL DEFAULT 1,
    disabled_at TIMESTAMPTZ NULL,
    revoked_at  TIMESTAMPTZ NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_business_client_audiences PRIMARY KEY (id),
    CONSTRAINT uq_business_client_audiences_aud UNIQUE (client_id, audience),
    CONSTRAINT fk_business_client_audiences_client FOREIGN KEY (client_id)
        REFERENCES business_auth.clients (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_client_audiences_aud CHECK (
        btrim(audience) <> '' AND char_length(audience) <= 512
    ),
    CONSTRAINT chk_business_client_audiences_state CHECK (state IN ('ACTIVE', 'DISABLED', 'REVOKED')),
    CONSTRAINT chk_business_client_audiences_ended CHECK (
        (state = 'DISABLED') = (disabled_at IS NOT NULL)
        AND (state = 'REVOKED') = (revoked_at IS NOT NULL)
    ),
    CONSTRAINT chk_business_client_audiences_revision CHECK (revision >= 1)
);

CREATE INDEX idx_business_client_audiences_client_state
    ON business_auth.client_audiences (client_id, state);

CREATE TABLE business_auth.admission_scopes (
    id           UUID        NOT NULL,
    admission_id UUID        NOT NULL,
    scope        TEXT        NOT NULL,
    tenant_id    UUID        NULL,
    state        TEXT        NOT NULL DEFAULT 'ACTIVE',
    revision     BIGINT      NOT NULL DEFAULT 1,
    revoked_at   TIMESTAMPTZ NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_business_admission_scopes PRIMARY KEY (id),
    CONSTRAINT fk_business_admission_scopes_admission FOREIGN KEY (admission_id)
        REFERENCES business_auth.client_admissions (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_admission_scopes_tenant FOREIGN KEY (tenant_id)
        REFERENCES business_auth.tenants (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_admission_scopes_scope CHECK (scope IN ('tenant', 'business')),
    CONSTRAINT chk_business_admission_scopes_tenant CHECK (
        (scope = 'tenant' AND tenant_id IS NOT NULL)
        OR (scope = 'business' AND tenant_id IS NULL)
    ),
    CONSTRAINT chk_business_admission_scopes_state CHECK (state IN ('ACTIVE', 'DISABLED', 'REVOKED')),
    CONSTRAINT chk_business_admission_scopes_revoked CHECK (
        (state = 'REVOKED' AND revoked_at IS NOT NULL)
        OR (state <> 'REVOKED' AND revoked_at IS NULL)
    ),
    CONSTRAINT chk_business_admission_scopes_revision CHECK (revision >= 1)
);

CREATE UNIQUE INDEX uq_business_admission_scopes_tenant
    ON business_auth.admission_scopes (admission_id, tenant_id)
    WHERE scope = 'tenant';

CREATE UNIQUE INDEX uq_business_admission_scopes_business
    ON business_auth.admission_scopes (admission_id)
    WHERE scope = 'business';

CREATE INDEX idx_business_admission_scopes_tenant
    ON business_auth.admission_scopes (tenant_id)
    WHERE tenant_id IS NOT NULL;

CREATE TABLE business_auth.service_keys (
    id                  UUID        NOT NULL,
    client_id           UUID        NOT NULL,
    client_kind         TEXT        NOT NULL DEFAULT 'confidential',
    kid                 TEXT        NOT NULL,
    key_source          TEXT        NOT NULL,
    public_key_jwk_json JSONB       NULL,
    managed_jwks_uri    TEXT        NULL,
    managed_jwks_digest TEXT        NULL,
    owner_principal_id  UUID        NOT NULL,
    owner_kind          TEXT        NOT NULL DEFAULT 'human',
    state               TEXT        NOT NULL DEFAULT 'ACTIVE',
    valid_from          TIMESTAMPTZ NOT NULL,
    valid_until         TIMESTAMPTZ NOT NULL,
    retired_at          TIMESTAMPTZ NULL,
    revision            BIGINT      NOT NULL DEFAULT 1,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_business_service_keys PRIMARY KEY (id),
    CONSTRAINT uq_business_service_keys_client_kid UNIQUE (client_id, kid),
    CONSTRAINT fk_business_service_keys_client FOREIGN KEY (client_id, client_kind)
        REFERENCES business_auth.clients (id, kind) ON DELETE RESTRICT,
    CONSTRAINT fk_business_service_keys_owner FOREIGN KEY (owner_principal_id, owner_kind)
        REFERENCES business_auth.principals (id, kind) ON DELETE RESTRICT,
    CONSTRAINT chk_business_service_keys_ckind CHECK (client_kind = 'confidential'),
    CONSTRAINT chk_business_service_keys_okind CHECK (owner_kind = 'human'),
    CONSTRAINT chk_business_service_keys_kid CHECK (btrim(kid) <> '' AND char_length(kid) <= 128),
    CONSTRAINT chk_business_service_keys_source CHECK (key_source IN ('public_jwk', 'managed_jwks')),
    CONSTRAINT chk_business_service_keys_material CHECK (
        (
            key_source = 'public_jwk'
            AND public_key_jwk_json IS NOT NULL
            AND jsonb_typeof(public_key_jwk_json) = 'object'
            AND managed_jwks_uri IS NULL
            AND managed_jwks_digest IS NULL
        )
        OR (
            key_source = 'managed_jwks'
            AND managed_jwks_uri IS NOT NULL
            AND btrim(managed_jwks_uri) <> ''
            AND char_length(managed_jwks_uri) <= 1024
            AND managed_jwks_digest IS NOT NULL
            AND managed_jwks_digest ~ '^[0-9a-f]{64}$'
            AND public_key_jwk_json IS NULL
        )
    ),
    CONSTRAINT chk_business_service_keys_state CHECK (state IN ('ACTIVE', 'RETIRED')),
    CONSTRAINT chk_business_service_keys_validity CHECK (valid_until > valid_from),
    CONSTRAINT chk_business_service_keys_retired CHECK (
        (state = 'RETIRED' AND retired_at IS NOT NULL)
        OR (state <> 'RETIRED' AND retired_at IS NULL)
    ),
    CONSTRAINT chk_business_service_keys_revision CHECK (revision >= 1)
);

CREATE INDEX idx_business_service_keys_client_state
    ON business_auth.service_keys (client_id, state);

CREATE INDEX idx_business_service_keys_owner
    ON business_auth.service_keys (owner_principal_id);

-- ---------------------------------------------------------------------------
-- 5. Least-privilege grants for new business_auth tables
-- ---------------------------------------------------------------------------

REVOKE ALL ON TABLE
    business_auth.provider_bindings,
    business_auth.client_redirects,
    business_auth.client_audiences,
    business_auth.admission_scopes,
    business_auth.service_keys
FROM PUBLIC, "${runtimeRole}";

-- No physical delete (#1293 round 2, R2-D10): an ended row changes state and keeps its id; no DELETE, no TRUNCATE.
GRANT SELECT, INSERT, UPDATE ON TABLE
    business_auth.provider_bindings,
    business_auth.client_redirects,
    business_auth.client_audiences,
    business_auth.admission_scopes,
    business_auth.service_keys
TO "${runtimeRole}";
