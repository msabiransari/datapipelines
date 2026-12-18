-- =============================================================================
-- business_auth V1 — Optional Business identities and authorization metadata
-- (#1292 A01a, metadata-db.md §4B / §7.15)
--
-- Applied programmatically ONLY when datapipelines.business.enabled=true, by the
-- verified migration login, into schema `business_auth` with its own history
-- table `business_auth.flyway_schema_history`. Public Flyway history is untouched.
--
-- Rules enforced here:
--   * No triggers; updated_at is application-maintained.
--   * All timestamps are TIMESTAMPTZ.
--   * JSONB columns carry the `_json` suffix, and no non-JSONB column does.
--   * All constraints and indexes are explicitly named.
--   * Zero FKs to System `public.users` or `public.workspace_members`.
--   * Explicit least-privilege lockdown for `${runtimeRole}` and zero PUBLIC access.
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
-- 1. Portable definitions (staged for P02; never reference local grants/custom roles)
-- ---------------------------------------------------------------------------

CREATE TABLE business_auth.permissions (
    id                 UUID        NOT NULL,
    code               TEXT        NOT NULL,
    owner_workspace_id UUID        NOT NULL,
    delegable          BOOLEAN     NOT NULL DEFAULT FALSE,
    privileged         BOOLEAN     NOT NULL DEFAULT FALSE,
    retired_at         TIMESTAMPTZ NULL,
    retired_reason     TEXT        NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_permissions PRIMARY KEY (id),
    CONSTRAINT uq_business_permissions_code UNIQUE (code),
    CONSTRAINT chk_business_permissions_code CHECK (btrim(code) <> '' AND char_length(code) <= 96),
    CONSTRAINT chk_business_permissions_retired CHECK (
        (retired_at IS NULL AND retired_reason IS NULL)
        OR (retired_at IS NOT NULL AND retired_reason IS NOT NULL AND btrim(retired_reason) <> '')
    )
);
CREATE INDEX idx_business_permissions_owner ON business_auth.permissions (owner_workspace_id);

CREATE TABLE business_auth.permission_versions (
    permission_id  UUID        NOT NULL,
    version        INTEGER     NOT NULL,
    status         TEXT        NOT NULL,
    content_digest TEXT        NOT NULL,
    content_json   JSONB       NOT NULL,
    delegable      BOOLEAN     NOT NULL,
    privileged     BOOLEAN     NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    released_at    TIMESTAMPTZ NULL,
    CONSTRAINT pk_business_permission_versions PRIMARY KEY (permission_id, version),
    CONSTRAINT fk_business_permission_versions_perm FOREIGN KEY (permission_id)
        REFERENCES business_auth.permissions (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_permission_versions_ver CHECK (version >= 1),
    CONSTRAINT chk_business_permission_versions_status CHECK (status IN ('DRAFT', 'RELEASED', 'DISCARDED')),
    CONSTRAINT chk_business_permission_versions_digest CHECK (content_digest ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_business_permission_versions_content CHECK (jsonb_typeof(content_json) = 'object'),
    CONSTRAINT chk_business_permission_versions_released CHECK ((status = 'RELEASED') = (released_at IS NOT NULL))
);
CREATE UNIQUE INDEX uq_business_permission_versions_one_draft
    ON business_auth.permission_versions (permission_id) WHERE status = 'DRAFT';

-- Shared code reservation across standard and custom roles, including retired names.
CREATE TABLE business_auth.role_codes (
    code        TEXT        NOT NULL,
    namespace   TEXT        NOT NULL,
    role_id     UUID        NOT NULL,
    reserved_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_role_codes PRIMARY KEY (code),
    CONSTRAINT uq_business_role_codes_ns_id UNIQUE (namespace, role_id),
    CONSTRAINT chk_business_role_codes_code CHECK (btrim(code) <> '' AND char_length(code) <= 96),
    CONSTRAINT chk_business_role_codes_ns CHECK (namespace IN ('standard', 'custom'))
);

CREATE TABLE business_auth.standard_roles (
    id                 UUID        NOT NULL,
    code               TEXT        NOT NULL,
    owner_workspace_id UUID        NOT NULL,
    reserved           BOOLEAN     NOT NULL DEFAULT FALSE,
    retired_at         TIMESTAMPTZ NULL,
    retired_reason     TEXT        NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_standard_roles PRIMARY KEY (id),
    CONSTRAINT uq_business_standard_roles_code UNIQUE (code),
    CONSTRAINT fk_business_standard_roles_code FOREIGN KEY (code)
        REFERENCES business_auth.role_codes (code) ON DELETE RESTRICT,
    CONSTRAINT chk_business_standard_roles_code CHECK (btrim(code) <> '' AND char_length(code) <= 96),
    CONSTRAINT chk_business_standard_roles_retired CHECK (
        (retired_at IS NULL AND retired_reason IS NULL)
        OR (retired_at IS NOT NULL AND retired_reason IS NOT NULL AND btrim(retired_reason) <> '')
    )
);
CREATE INDEX idx_business_standard_roles_owner ON business_auth.standard_roles (owner_workspace_id);

CREATE TABLE business_auth.standard_role_versions (
    role_id        UUID        NOT NULL,
    version        INTEGER     NOT NULL,
    status         TEXT        NOT NULL,
    content_digest TEXT        NOT NULL,
    content_json   JSONB       NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    released_at    TIMESTAMPTZ NULL,
    CONSTRAINT pk_business_standard_role_versions PRIMARY KEY (role_id, version),
    CONSTRAINT fk_business_standard_role_versions_role FOREIGN KEY (role_id)
        REFERENCES business_auth.standard_roles (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_standard_role_versions_ver CHECK (version >= 1),
    CONSTRAINT chk_business_standard_role_versions_status CHECK (status IN ('DRAFT', 'RELEASED', 'DISCARDED')),
    CONSTRAINT chk_business_standard_role_versions_digest CHECK (content_digest ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_business_standard_role_versions_content CHECK (jsonb_typeof(content_json) = 'object'),
    CONSTRAINT chk_business_standard_role_versions_released CHECK ((status = 'RELEASED') = (released_at IS NOT NULL))
);
CREATE UNIQUE INDEX uq_business_standard_role_versions_one_draft
    ON business_auth.standard_role_versions (role_id) WHERE status = 'DRAFT';

CREATE TABLE business_auth.policies (
    id                 UUID        NOT NULL,
    code               TEXT        NOT NULL,
    owner_workspace_id UUID        NOT NULL,
    retired_at         TIMESTAMPTZ NULL,
    retired_reason     TEXT        NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_policies PRIMARY KEY (id),
    CONSTRAINT uq_business_policies_code UNIQUE (code),
    CONSTRAINT chk_business_policies_code CHECK (btrim(code) <> '' AND char_length(code) <= 96),
    CONSTRAINT chk_business_policies_retired CHECK (
        (retired_at IS NULL AND retired_reason IS NULL)
        OR (retired_at IS NOT NULL AND retired_reason IS NOT NULL AND btrim(retired_reason) <> '')
    )
);
CREATE INDEX idx_business_policies_owner ON business_auth.policies (owner_workspace_id);

CREATE TABLE business_auth.policy_versions (
    policy_id      UUID        NOT NULL,
    version        INTEGER     NOT NULL,
    status         TEXT        NOT NULL,
    content_digest TEXT        NOT NULL,
    content_json   JSONB       NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    released_at    TIMESTAMPTZ NULL,
    CONSTRAINT pk_business_policy_versions PRIMARY KEY (policy_id, version),
    CONSTRAINT fk_business_policy_versions_policy FOREIGN KEY (policy_id)
        REFERENCES business_auth.policies (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_policy_versions_ver CHECK (version >= 1),
    CONSTRAINT chk_business_policy_versions_status CHECK (status IN ('DRAFT', 'RELEASED', 'DISCARDED')),
    CONSTRAINT chk_business_policy_versions_digest CHECK (content_digest ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_business_policy_versions_content CHECK (jsonb_typeof(content_json) = 'object'),
    CONSTRAINT chk_business_policy_versions_released CHECK ((status = 'RELEASED') = (released_at IS NOT NULL))
);
CREATE UNIQUE INDEX uq_business_policy_versions_one_draft
    ON business_auth.policy_versions (policy_id) WHERE status = 'DRAFT';

CREATE TABLE business_auth.role_permissions (
    role_id            UUID    NOT NULL,
    role_version       INTEGER NOT NULL,
    permission_id      UUID    NOT NULL,
    permission_version INTEGER NOT NULL,
    CONSTRAINT pk_business_role_permissions PRIMARY KEY (role_id, role_version, permission_id),
    CONSTRAINT uq_business_role_permissions_pair UNIQUE (role_id, role_version, permission_id, permission_version),
    CONSTRAINT fk_business_role_permissions_role FOREIGN KEY (role_id, role_version)
        REFERENCES business_auth.standard_role_versions (role_id, version) ON DELETE RESTRICT,
    CONSTRAINT fk_business_role_permissions_perm FOREIGN KEY (permission_id, permission_version)
        REFERENCES business_auth.permission_versions (permission_id, version) ON DELETE RESTRICT
);
CREATE INDEX idx_business_role_permissions_perm ON business_auth.role_permissions (permission_id, permission_version);

CREATE TABLE business_auth.policy_permissions (
    policy_id          UUID    NOT NULL,
    policy_version     INTEGER NOT NULL,
    permission_id      UUID    NOT NULL,
    permission_version INTEGER NOT NULL,
    CONSTRAINT pk_business_policy_permissions PRIMARY KEY (policy_id, policy_version, permission_id),
    CONSTRAINT uq_business_policy_permissions_pair UNIQUE (policy_id, policy_version, permission_id, permission_version),
    CONSTRAINT fk_business_policy_permissions_policy FOREIGN KEY (policy_id, policy_version)
        REFERENCES business_auth.policy_versions (policy_id, version) ON DELETE RESTRICT,
    CONSTRAINT fk_business_policy_permissions_perm FOREIGN KEY (permission_id, permission_version)
        REFERENCES business_auth.permission_versions (permission_id, version) ON DELETE RESTRICT
);
CREATE INDEX idx_business_policy_permissions_perm ON business_auth.policy_permissions (permission_id, permission_version);

-- ---------------------------------------------------------------------------
-- 2. Local selection and installation singleton
-- ---------------------------------------------------------------------------

CREATE TABLE business_auth.tenants (
    id           UUID        NOT NULL,
    code         TEXT        NOT NULL,
    display_name TEXT        NOT NULL,
    is_default   BOOLEAN     NOT NULL DEFAULT FALSE,
    status       TEXT        NOT NULL DEFAULT 'ACTIVE',
    revision     BIGINT      NOT NULL DEFAULT 1,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_tenants PRIMARY KEY (id),
    CONSTRAINT uq_business_tenants_code UNIQUE (code),
    CONSTRAINT chk_business_tenants_code CHECK (btrim(code) <> '' AND char_length(code) <= 96),
    CONSTRAINT chk_business_tenants_display CHECK (btrim(display_name) <> '' AND char_length(display_name) <= 256),
    CONSTRAINT chk_business_tenants_status CHECK (status IN ('ACTIVE', 'DISABLED')),
    CONSTRAINT chk_business_tenants_revision CHECK (revision >= 1)
);
CREATE UNIQUE INDEX uq_business_tenants_one_default
    ON business_auth.tenants (is_default) WHERE is_default = TRUE;

CREATE TABLE business_auth.installation (
    singleton_key          SMALLINT    NOT NULL DEFAULT 1,
    installation_id        UUID        NOT NULL,
    restore_epoch          BIGINT      NOT NULL DEFAULT 1,
    authorization_revision BIGINT      NOT NULL DEFAULT 1,
    multi_tenant_enabled   BOOLEAN     NOT NULL DEFAULT FALSE,
    default_tenant_id      UUID        NOT NULL,
    setup_completed        BOOLEAN     NOT NULL DEFAULT FALSE,
    setup_completed_at     TIMESTAMPTZ NULL,
    service_state          TEXT        NOT NULL DEFAULT 'ENABLED',
    created_at             TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at             TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_installation PRIMARY KEY (singleton_key),
    CONSTRAINT fk_business_installation_default_tenant FOREIGN KEY (default_tenant_id)
        REFERENCES business_auth.tenants (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_installation_singleton CHECK (singleton_key = 1),
    CONSTRAINT chk_business_installation_restore_epoch CHECK (restore_epoch >= 1),
    CONSTRAINT chk_business_installation_auth_rev CHECK (authorization_revision >= 1),
    CONSTRAINT chk_business_installation_setup CHECK (
        (setup_completed AND setup_completed_at IS NOT NULL)
        OR (NOT setup_completed AND setup_completed_at IS NULL)
    ),
    CONSTRAINT chk_business_installation_service_state CHECK (service_state IN ('ENABLED', 'DISABLED'))
);

CREATE TABLE business_auth.active_manifest (
    kind                   TEXT        NOT NULL,
    definition_id          UUID        NOT NULL,
    selected_version       INTEGER     NOT NULL,
    authorization_revision BIGINT      NOT NULL,
    permission_id          UUID        NULL,
    permission_version     INTEGER     NULL,
    standard_role_id       UUID        NULL,
    standard_role_version  INTEGER     NULL,
    policy_id              UUID        NULL,
    policy_version         INTEGER     NULL,
    activated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_active_manifest PRIMARY KEY (kind, definition_id),
    CONSTRAINT fk_business_active_manifest_perm FOREIGN KEY (permission_id, permission_version)
        REFERENCES business_auth.permission_versions (permission_id, version) ON DELETE RESTRICT,
    CONSTRAINT fk_business_active_manifest_role FOREIGN KEY (standard_role_id, standard_role_version)
        REFERENCES business_auth.standard_role_versions (role_id, version) ON DELETE RESTRICT,
    CONSTRAINT fk_business_active_manifest_policy FOREIGN KEY (policy_id, policy_version)
        REFERENCES business_auth.policy_versions (policy_id, version) ON DELETE RESTRICT,
    CONSTRAINT chk_business_active_manifest_kind CHECK (kind IN ('permission', 'standard_role', 'policy')),
    CONSTRAINT chk_business_active_manifest_ver CHECK (selected_version >= 1),
    CONSTRAINT chk_business_active_manifest_rev CHECK (authorization_revision >= 1),
    CONSTRAINT chk_business_active_manifest_pin CHECK (
        (kind = 'permission' AND permission_id = definition_id AND permission_version = selected_version
            AND standard_role_id IS NULL AND standard_role_version IS NULL
            AND policy_id IS NULL AND policy_version IS NULL)
        OR (kind = 'standard_role' AND standard_role_id = definition_id AND standard_role_version = selected_version
            AND permission_id IS NULL AND permission_version IS NULL
            AND policy_id IS NULL AND policy_version IS NULL)
        OR (kind = 'policy' AND policy_id = definition_id AND policy_version = selected_version
            AND permission_id IS NULL AND permission_version IS NULL
            AND standard_role_id IS NULL AND standard_role_version IS NULL)
    )
);
CREATE INDEX idx_business_active_manifest_perm
    ON business_auth.active_manifest (permission_id, permission_version) WHERE permission_id IS NOT NULL;
CREATE INDEX idx_business_active_manifest_role
    ON business_auth.active_manifest (standard_role_id, standard_role_version) WHERE standard_role_id IS NOT NULL;
CREATE INDEX idx_business_active_manifest_policy
    ON business_auth.active_manifest (policy_id, policy_version) WHERE policy_id IS NOT NULL;
CREATE INDEX idx_business_active_manifest_rev ON business_auth.active_manifest (authorization_revision);

CREATE TABLE business_auth.custom_roles (
    id             UUID        NOT NULL,
    code           TEXT        NOT NULL,
    status         TEXT        NOT NULL DEFAULT 'ACTIVE',
    active_version INTEGER     NULL,
    revision       BIGINT      NOT NULL DEFAULT 1,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_custom_roles PRIMARY KEY (id),
    CONSTRAINT uq_business_custom_roles_code UNIQUE (code),
    CONSTRAINT fk_business_custom_roles_code FOREIGN KEY (code)
        REFERENCES business_auth.role_codes (code) ON DELETE RESTRICT,
    CONSTRAINT chk_business_custom_roles_code CHECK (btrim(code) <> '' AND char_length(code) <= 96),
    CONSTRAINT chk_business_custom_roles_status CHECK (status IN ('ACTIVE', 'DISABLED', 'RETIRED')),
    CONSTRAINT chk_business_custom_roles_active_ver CHECK (active_version IS NULL OR active_version >= 1),
    CONSTRAINT chk_business_custom_roles_revision CHECK (revision >= 1)
);

CREATE TABLE business_auth.custom_role_versions (
    custom_role_id UUID        NOT NULL,
    version        INTEGER     NOT NULL,
    status         TEXT        NOT NULL,
    content_digest TEXT        NOT NULL,
    content_json   JSONB       NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    released_at    TIMESTAMPTZ NULL,
    CONSTRAINT pk_business_custom_role_versions PRIMARY KEY (custom_role_id, version),
    CONSTRAINT fk_business_custom_role_versions_role FOREIGN KEY (custom_role_id)
        REFERENCES business_auth.custom_roles (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_custom_role_versions_ver CHECK (version >= 1),
    CONSTRAINT chk_business_custom_role_versions_status CHECK (status IN ('DRAFT', 'RELEASED', 'DISCARDED')),
    CONSTRAINT chk_business_custom_role_versions_digest CHECK (content_digest ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_business_custom_role_versions_content CHECK (jsonb_typeof(content_json) = 'object'),
    CONSTRAINT chk_business_custom_role_versions_released CHECK ((status = 'RELEASED') = (released_at IS NOT NULL))
);
CREATE UNIQUE INDEX uq_business_custom_role_versions_one_draft
    ON business_auth.custom_role_versions (custom_role_id) WHERE status = 'DRAFT';

CREATE TABLE business_auth.custom_role_permissions (
    custom_role_id      UUID    NOT NULL,
    custom_role_version INTEGER NOT NULL,
    permission_id       UUID    NOT NULL,
    permission_version  INTEGER NOT NULL,
    CONSTRAINT pk_business_custom_role_permissions PRIMARY KEY (custom_role_id, custom_role_version, permission_id),
    CONSTRAINT uq_business_custom_role_permissions_pair UNIQUE (
        custom_role_id, custom_role_version, permission_id, permission_version
    ),
    CONSTRAINT fk_business_custom_role_permissions_role FOREIGN KEY (custom_role_id, custom_role_version)
        REFERENCES business_auth.custom_role_versions (custom_role_id, version) ON DELETE RESTRICT,
    CONSTRAINT fk_business_custom_role_permissions_perm FOREIGN KEY (permission_id, permission_version)
        REFERENCES business_auth.permission_versions (permission_id, version) ON DELETE RESTRICT
);
CREATE INDEX idx_business_custom_role_permissions_perm
    ON business_auth.custom_role_permissions (permission_id, permission_version);

CREATE TABLE business_auth.role_generations (
    role_namespace      TEXT        NOT NULL,
    role_id             UUID        NOT NULL,
    per_role_generation BIGINT      NOT NULL DEFAULT 1,
    eviction_generation BIGINT      NOT NULL DEFAULT 1,
    standard_role_id    UUID        NULL,
    custom_role_id      UUID        NULL,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_role_generations PRIMARY KEY (role_namespace, role_id),
    CONSTRAINT fk_business_role_generations_std FOREIGN KEY (standard_role_id)
        REFERENCES business_auth.standard_roles (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_role_generations_custom FOREIGN KEY (custom_role_id)
        REFERENCES business_auth.custom_roles (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_role_generations_ns CHECK (role_namespace IN ('standard', 'custom')),
    CONSTRAINT chk_business_role_generations_per_role CHECK (per_role_generation >= 1),
    CONSTRAINT chk_business_role_generations_eviction CHECK (eviction_generation >= 1),
    CONSTRAINT chk_business_role_generations_target CHECK (
        (role_namespace = 'standard' AND standard_role_id = role_id AND custom_role_id IS NULL)
        OR (role_namespace = 'custom' AND custom_role_id = role_id AND standard_role_id IS NULL)
    )
);
CREATE INDEX idx_business_role_generations_std
    ON business_auth.role_generations (standard_role_id) WHERE standard_role_id IS NOT NULL;
CREATE INDEX idx_business_role_generations_custom
    ON business_auth.role_generations (custom_role_id) WHERE custom_role_id IS NOT NULL;

CREATE TABLE business_auth.datasource_bindings (
    id                       UUID        NOT NULL,
    workspace_id             UUID        NOT NULL,
    logical_name             TEXT        NOT NULL,
    physical_datasource_name TEXT        NOT NULL,
    status                   TEXT        NOT NULL DEFAULT 'ACTIVE',
    revision                 BIGINT      NOT NULL DEFAULT 1,
    created_at               TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at               TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_datasource_bindings PRIMARY KEY (id),
    CONSTRAINT uq_business_datasource_bindings_ws_name UNIQUE (workspace_id, logical_name),
    CONSTRAINT chk_business_datasource_bindings_logical CHECK (btrim(logical_name) <> '' AND char_length(logical_name) <= 128),
    CONSTRAINT chk_business_datasource_bindings_physical CHECK (
        btrim(physical_datasource_name) <> '' AND char_length(physical_datasource_name) <= 128
    ),
    CONSTRAINT chk_business_datasource_bindings_status CHECK (status IN ('ACTIVE', 'DISABLED')),
    CONSTRAINT chk_business_datasource_bindings_revision CHECK (revision >= 1)
);
CREATE INDEX idx_business_datasource_bindings_physical
    ON business_auth.datasource_bindings (physical_datasource_name);

-- ---------------------------------------------------------------------------
-- 3. Local identities (never FK to System public.users or workspace_members)
-- ---------------------------------------------------------------------------

CREATE TABLE business_auth.principals (
    id                 UUID        NOT NULL,
    kind               TEXT        NOT NULL,
    status             TEXT        NOT NULL DEFAULT 'ACTIVE',
    owner_principal_id UUID        NULL,
    owner_kind         TEXT        NULL,
    revision           BIGINT      NOT NULL DEFAULT 1,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_principals PRIMARY KEY (id),
    CONSTRAINT uq_business_principals_id_kind UNIQUE (id, kind),
    CONSTRAINT fk_business_principals_owner FOREIGN KEY (owner_principal_id, owner_kind)
        REFERENCES business_auth.principals (id, kind) ON DELETE RESTRICT,
    CONSTRAINT chk_business_principals_kind CHECK (kind IN ('human', 'service')),
    CONSTRAINT chk_business_principals_status CHECK (status IN ('ACTIVE', 'DISABLED', 'REVOKED')),
    CONSTRAINT chk_business_principals_owner CHECK (
        (kind = 'human' AND owner_principal_id IS NULL AND owner_kind IS NULL)
        OR (kind = 'service' AND owner_principal_id IS NOT NULL AND owner_kind = 'human' AND owner_principal_id <> id)
    ),
    CONSTRAINT chk_business_principals_revision CHECK (revision >= 1)
);
CREATE INDEX idx_business_principals_owner
    ON business_auth.principals (owner_principal_id) WHERE owner_principal_id IS NOT NULL;

CREATE TABLE business_auth.identity_links (
    id              UUID        NOT NULL,
    principal_id    UUID        NOT NULL,
    principal_kind  TEXT        NOT NULL DEFAULT 'human',
    issuer          TEXT        NOT NULL,
    subject         TEXT        NOT NULL,
    status          TEXT        NOT NULL,
    revision        BIGINT      NOT NULL DEFAULT 1,
    source_revision BIGINT      NOT NULL DEFAULT 1,
    revoked_at      TIMESTAMPTZ NULL,
    revoked_reason  TEXT        NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_identity_links PRIMARY KEY (id),
    CONSTRAINT uq_business_identity_links_issuer_subject UNIQUE (issuer, subject),
    CONSTRAINT fk_business_identity_links_human FOREIGN KEY (principal_id, principal_kind)
        REFERENCES business_auth.principals (id, kind) ON DELETE RESTRICT,
    CONSTRAINT chk_business_identity_links_pkind CHECK (principal_kind = 'human'),
    CONSTRAINT chk_business_identity_links_issuer CHECK (btrim(issuer) <> '' AND char_length(issuer) <= 512),
    CONSTRAINT chk_business_identity_links_subject CHECK (btrim(subject) <> '' AND char_length(subject) <= 512),
    CONSTRAINT chk_business_identity_links_status CHECK (status IN ('PENDING', 'ACTIVE', 'REVOKED', 'QUARANTINED')),
    CONSTRAINT chk_business_identity_links_revision CHECK (revision >= 1),
    CONSTRAINT chk_business_identity_links_source_rev CHECK (source_revision >= 1),
    CONSTRAINT chk_business_identity_links_revoked CHECK (
        (status = 'REVOKED' AND revoked_at IS NOT NULL)
        OR (status <> 'REVOKED' AND revoked_at IS NULL)
    )
);
CREATE INDEX idx_business_identity_links_principal ON business_auth.identity_links (principal_id);

CREATE TABLE business_auth.memberships (
    id           UUID        NOT NULL,
    tenant_id    UUID        NOT NULL,
    principal_id UUID        NOT NULL,
    status       TEXT        NOT NULL DEFAULT 'ACTIVE',
    valid_from   TIMESTAMPTZ NOT NULL,
    valid_until  TIMESTAMPTZ NULL,
    revision     BIGINT      NOT NULL DEFAULT 1,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_memberships PRIMARY KEY (id),
    CONSTRAINT uq_business_memberships_tenant_principal UNIQUE (tenant_id, principal_id),
    CONSTRAINT fk_business_memberships_tenant FOREIGN KEY (tenant_id)
        REFERENCES business_auth.tenants (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_memberships_principal FOREIGN KEY (principal_id)
        REFERENCES business_auth.principals (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_memberships_status CHECK (status IN ('ACTIVE', 'DISABLED', 'REVOKED')),
    CONSTRAINT chk_business_memberships_interval CHECK (valid_until IS NULL OR valid_until > valid_from),
    CONSTRAINT chk_business_memberships_revision CHECK (revision >= 1)
);
CREATE INDEX idx_business_memberships_principal ON business_auth.memberships (principal_id);

CREATE TABLE business_auth.clients (
    id         UUID        NOT NULL,
    code       TEXT        NOT NULL,
    kind       TEXT        NOT NULL,
    enabled    BOOLEAN     NOT NULL DEFAULT TRUE,
    revision   BIGINT      NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_clients PRIMARY KEY (id),
    CONSTRAINT uq_business_clients_code UNIQUE (code),
    CONSTRAINT uq_business_clients_id_kind UNIQUE (id, kind),
    CONSTRAINT chk_business_clients_code CHECK (btrim(code) <> '' AND char_length(code) <= 96),
    CONSTRAINT chk_business_clients_kind CHECK (kind IN ('browser', 'native', 'confidential')),
    CONSTRAINT chk_business_clients_revision CHECK (revision >= 1)
);

CREATE TABLE business_auth.client_admissions (
    id           UUID        NOT NULL,
    client_id    UUID        NOT NULL,
    principal_id UUID        NOT NULL,
    audience     TEXT        NOT NULL,
    status       TEXT        NOT NULL DEFAULT 'ACTIVE',
    revision     BIGINT      NOT NULL DEFAULT 1,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_client_admissions PRIMARY KEY (id),
    CONSTRAINT uq_business_client_admissions_triple UNIQUE (client_id, principal_id, audience),
    CONSTRAINT fk_business_client_admissions_client FOREIGN KEY (client_id)
        REFERENCES business_auth.clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_client_admissions_principal FOREIGN KEY (principal_id)
        REFERENCES business_auth.principals (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_client_admissions_audience CHECK (btrim(audience) <> '' AND char_length(audience) <= 512),
    CONSTRAINT chk_business_client_admissions_status CHECK (status IN ('ACTIVE', 'REVOKED')),
    CONSTRAINT chk_business_client_admissions_revision CHECK (revision >= 1)
);
CREATE INDEX idx_business_client_admissions_principal ON business_auth.client_admissions (principal_id);

CREATE TABLE business_auth.service_mappings (
    client_id            UUID        NOT NULL,
    client_kind          TEXT        NOT NULL DEFAULT 'confidential',
    service_principal_id UUID        NOT NULL,
    principal_kind       TEXT        NOT NULL DEFAULT 'service',
    revision             BIGINT      NOT NULL DEFAULT 1,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_service_mappings PRIMARY KEY (client_id),
    CONSTRAINT fk_business_service_mappings_client FOREIGN KEY (client_id, client_kind)
        REFERENCES business_auth.clients (id, kind) ON DELETE RESTRICT,
    CONSTRAINT fk_business_service_mappings_service FOREIGN KEY (service_principal_id, principal_kind)
        REFERENCES business_auth.principals (id, kind) ON DELETE RESTRICT,
    CONSTRAINT chk_business_service_mappings_ckind CHECK (client_kind = 'confidential'),
    CONSTRAINT chk_business_service_mappings_pkind CHECK (principal_kind = 'service'),
    CONSTRAINT chk_business_service_mappings_revision CHECK (revision >= 1)
);
CREATE INDEX idx_business_service_mappings_service ON business_auth.service_mappings (service_principal_id);

-- ---------------------------------------------------------------------------
-- 4. Local grants and sessions
-- ---------------------------------------------------------------------------

CREATE TABLE business_auth.assignments (
    id                  UUID        NOT NULL,
    principal_id        UUID        NOT NULL,
    role_namespace      TEXT        NOT NULL,
    role_id             UUID        NOT NULL,
    standard_role_id    UUID        NULL,
    custom_role_id      UUID        NULL,
    custom_role_version INTEGER     NULL,
    scope               TEXT        NOT NULL,
    tenant_id           UUID        NULL,
    status              TEXT        NOT NULL DEFAULT 'ACTIVE',
    provenance          TEXT        NOT NULL,
    grant_revision      BIGINT      NOT NULL DEFAULT 1,
    source_revision     BIGINT      NOT NULL DEFAULT 1,
    valid_from          TIMESTAMPTZ NOT NULL,
    valid_until         TIMESTAMPTZ NULL,
    revoked_at          TIMESTAMPTZ NULL,
    revoked_reason      TEXT        NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_assignments PRIMARY KEY (id),
    CONSTRAINT fk_business_assignments_principal FOREIGN KEY (principal_id)
        REFERENCES business_auth.principals (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_assignments_std_role FOREIGN KEY (standard_role_id)
        REFERENCES business_auth.standard_roles (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_assignments_custom_role_ver FOREIGN KEY (custom_role_id, custom_role_version)
        REFERENCES business_auth.custom_role_versions (custom_role_id, version) ON DELETE RESTRICT,
    CONSTRAINT fk_business_assignments_tenant FOREIGN KEY (tenant_id)
        REFERENCES business_auth.tenants (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_assignments_role_ns CHECK (role_namespace IN ('standard', 'custom')),
    CONSTRAINT chk_business_assignments_role_fk CHECK (
        (role_namespace = 'standard' AND standard_role_id = role_id
            AND custom_role_id IS NULL AND custom_role_version IS NULL)
        OR (role_namespace = 'custom' AND custom_role_id = role_id
            AND custom_role_version IS NOT NULL AND standard_role_id IS NULL)
    ),
    CONSTRAINT chk_business_assignments_scope CHECK (scope IN ('tenant', 'business')),
    CONSTRAINT chk_business_assignments_scope_tenant CHECK (
        (scope = 'tenant' AND tenant_id IS NOT NULL)
        OR (scope = 'business' AND tenant_id IS NULL)
    ),
    CONSTRAINT chk_business_assignments_status CHECK (status IN ('ACTIVE', 'DISABLED', 'REVOKED')),
    CONSTRAINT chk_business_assignments_provenance CHECK (btrim(provenance) <> '' AND char_length(provenance) <= 128),
    CONSTRAINT chk_business_assignments_grant_rev CHECK (grant_revision >= 1),
    CONSTRAINT chk_business_assignments_source_rev CHECK (source_revision >= 1),
    CONSTRAINT chk_business_assignments_interval CHECK (valid_until IS NULL OR valid_until > valid_from),
    CONSTRAINT chk_business_assignments_revoked CHECK (
        (status = 'REVOKED' AND revoked_at IS NOT NULL)
        OR (status <> 'REVOKED' AND revoked_at IS NULL)
    )
);
CREATE UNIQUE INDEX uq_business_assignments_active_start
    ON business_auth.assignments (principal_id, role_namespace, role_id, scope, tenant_id, valid_from)
    NULLS NOT DISTINCT WHERE status = 'ACTIVE';
CREATE INDEX idx_business_assignments_principal ON business_auth.assignments (principal_id, status);
CREATE INDEX idx_business_assignments_role ON business_auth.assignments (role_namespace, role_id);
CREATE INDEX idx_business_assignments_tenant ON business_auth.assignments (tenant_id) WHERE tenant_id IS NOT NULL;
CREATE INDEX idx_business_assignments_custom_ver
    ON business_auth.assignments (custom_role_id, custom_role_version) WHERE custom_role_id IS NOT NULL;

CREATE TABLE business_auth.sessions (
    sid                    UUID        NOT NULL,
    client_id              UUID        NOT NULL,
    subject_principal_id   UUID        NOT NULL,
    subject_kind           TEXT        NOT NULL DEFAULT 'human',
    actor_principal_id     UUID        NULL,
    actor_kind             TEXT        NULL,
    selected_assignment_id UUID        NULL,
    session_revision       BIGINT      NOT NULL DEFAULT 1,
    context_revision       BIGINT      NOT NULL DEFAULT 1,
    restore_epoch          BIGINT      NOT NULL,
    state                  TEXT        NOT NULL DEFAULT 'ACTIVE',
    expires_at             TIMESTAMPTZ NOT NULL,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at             TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_sessions PRIMARY KEY (sid),
    CONSTRAINT fk_business_sessions_client FOREIGN KEY (client_id)
        REFERENCES business_auth.clients (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_sessions_subject FOREIGN KEY (subject_principal_id, subject_kind)
        REFERENCES business_auth.principals (id, kind) ON DELETE RESTRICT,
    CONSTRAINT fk_business_sessions_actor FOREIGN KEY (actor_principal_id, actor_kind)
        REFERENCES business_auth.principals (id, kind) ON DELETE RESTRICT,
    CONSTRAINT fk_business_sessions_assignment FOREIGN KEY (selected_assignment_id)
        REFERENCES business_auth.assignments (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_sessions_skind CHECK (subject_kind = 'human'),
    CONSTRAINT chk_business_sessions_actor CHECK (
        (actor_principal_id IS NULL AND actor_kind IS NULL)
        OR (actor_principal_id IS NOT NULL AND actor_kind = 'human' AND actor_principal_id <> subject_principal_id)
    ),
    CONSTRAINT chk_business_sessions_srev CHECK (session_revision >= 1),
    CONSTRAINT chk_business_sessions_crev CHECK (context_revision >= 1),
    CONSTRAINT chk_business_sessions_epoch CHECK (restore_epoch >= 1),
    CONSTRAINT chk_business_sessions_state CHECK (state IN ('ACTIVE', 'PENDING_TRANSITION', 'REVOKED', 'EXPIRED')),
    CONSTRAINT chk_business_sessions_expiry CHECK (expires_at > created_at)
);
CREATE INDEX idx_business_sessions_subject ON business_auth.sessions (subject_principal_id, state);
CREATE INDEX idx_business_sessions_actor
    ON business_auth.sessions (actor_principal_id, state) WHERE actor_principal_id IS NOT NULL;
CREATE INDEX idx_business_sessions_assignment
    ON business_auth.sessions (selected_assignment_id) WHERE selected_assignment_id IS NOT NULL;
CREATE INDEX idx_business_sessions_client ON business_auth.sessions (client_id, state);

-- ---------------------------------------------------------------------------
-- 5. Local decisions, proofs, receipts and append-only audit
-- ---------------------------------------------------------------------------

CREATE TABLE business_auth.approvals (
    id                      UUID        NOT NULL,
    initiator_principal_id  UUID        NOT NULL,
    approver_principal_id   UUID        NOT NULL,
    scope                   TEXT        NOT NULL,
    tenant_id               UUID        NULL,
    change_digest           TEXT        NOT NULL,
    expected_revisions_json JSONB       NOT NULL,
    status                  TEXT        NOT NULL DEFAULT 'APPROVED',
    expires_at              TIMESTAMPTZ NOT NULL,
    consumed_at             TIMESTAMPTZ NULL,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_approvals PRIMARY KEY (id),
    CONSTRAINT fk_business_approvals_initiator FOREIGN KEY (initiator_principal_id)
        REFERENCES business_auth.principals (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_approvals_approver FOREIGN KEY (approver_principal_id)
        REFERENCES business_auth.principals (id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_approvals_tenant FOREIGN KEY (tenant_id)
        REFERENCES business_auth.tenants (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_approvals_distinct CHECK (initiator_principal_id <> approver_principal_id),
    CONSTRAINT chk_business_approvals_scope CHECK (scope IN ('business', 'tenant')),
    CONSTRAINT chk_business_approvals_scope_tenant CHECK (
        (scope = 'tenant' AND tenant_id IS NOT NULL)
        OR (scope = 'business' AND tenant_id IS NULL)
    ),
    CONSTRAINT chk_business_approvals_digest CHECK (change_digest ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_business_approvals_revisions CHECK (jsonb_typeof(expected_revisions_json) = 'object'),
    CONSTRAINT chk_business_approvals_status CHECK (status IN ('APPROVED', 'CONSUMED', 'REVOKED', 'EXPIRED')),
    CONSTRAINT chk_business_approvals_consumed CHECK (
        (status = 'CONSUMED' AND consumed_at IS NOT NULL)
        OR (status <> 'CONSUMED' AND consumed_at IS NULL)
    )
);
CREATE INDEX idx_business_approvals_initiator ON business_auth.approvals (initiator_principal_id);
CREATE INDEX idx_business_approvals_approver ON business_auth.approvals (approver_principal_id);
CREATE INDEX idx_business_approvals_digest ON business_auth.approvals (change_digest, status);

CREATE TABLE business_auth.setup_proofs (
    id                  UUID        NOT NULL,
    proof_digest        TEXT        NOT NULL,
    purpose             TEXT        NOT NULL,
    target_principal_id UUID        NOT NULL,
    operator_id         TEXT        NOT NULL,
    reviewer_id         TEXT        NULL,
    evidence_ref        TEXT        NOT NULL,
    reason_code         TEXT        NOT NULL,
    expected_revision   BIGINT      NOT NULL,
    restore_epoch       BIGINT      NOT NULL,
    status              TEXT        NOT NULL DEFAULT 'PENDING',
    expires_at          TIMESTAMPTZ NOT NULL,
    consumed_at         TIMESTAMPTZ NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_setup_proofs PRIMARY KEY (id),
    CONSTRAINT uq_business_setup_proofs_digest UNIQUE (proof_digest),
    CONSTRAINT uq_business_setup_proofs_evidence UNIQUE (evidence_ref),
    CONSTRAINT chk_business_setup_proofs_digest CHECK (proof_digest ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_business_setup_proofs_purpose CHECK (purpose IN ('bootstrap', 'recovery')),
    CONSTRAINT chk_business_setup_proofs_operator CHECK (
        btrim(operator_id) <> '' AND char_length(operator_id) <= 128 AND operator_id <> target_principal_id::text
    ),
    CONSTRAINT chk_business_setup_proofs_reviewer CHECK (
        (purpose = 'bootstrap' AND reviewer_id IS NULL)
        OR (purpose = 'recovery' AND reviewer_id IS NOT NULL AND btrim(reviewer_id) <> ''
            AND char_length(reviewer_id) <= 128 AND reviewer_id <> operator_id
            AND reviewer_id <> target_principal_id::text)
    ),
    CONSTRAINT chk_business_setup_proofs_evidence CHECK (btrim(evidence_ref) <> '' AND char_length(evidence_ref) <= 256),
    CONSTRAINT chk_business_setup_proofs_reason CHECK (btrim(reason_code) <> '' AND char_length(reason_code) <= 128),
    CONSTRAINT chk_business_setup_proofs_rev CHECK (expected_revision >= 1),
    CONSTRAINT chk_business_setup_proofs_epoch CHECK (restore_epoch >= 1),
    CONSTRAINT chk_business_setup_proofs_status CHECK (status IN ('PENDING', 'CONSUMED', 'SUPERSEDED', 'REVOKED')),
    CONSTRAINT chk_business_setup_proofs_consumed CHECK (
        (status = 'CONSUMED' AND consumed_at IS NOT NULL)
        OR (status <> 'CONSUMED' AND consumed_at IS NULL)
    )
);
CREATE INDEX idx_business_setup_proofs_target ON business_auth.setup_proofs (target_principal_id, status);

CREATE TABLE business_auth.command_receipts (
    id                   UUID        NOT NULL,
    command_identity_key TEXT        NOT NULL,
    caller_principal_id  UUID        NOT NULL,
    client_id            UUID        NULL,
    actor_principal_id   UUID        NULL,
    scope                TEXT        NOT NULL,
    tenant_id            UUID        NULL,
    command_kind         TEXT        NOT NULL,
    request_digest       TEXT        NOT NULL,
    state                TEXT        NOT NULL,
    transition_id        UUID        NULL,
    result_ref           TEXT        NULL,
    result_revision      BIGINT      NULL,
    correlation_id       UUID        NOT NULL,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_business_command_receipts PRIMARY KEY (id),
    CONSTRAINT uq_business_command_receipts_key UNIQUE (command_identity_key),
    CONSTRAINT chk_business_command_receipts_key CHECK (command_identity_key ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_business_command_receipts_scope CHECK (scope IN ('business', 'tenant')),
    CONSTRAINT chk_business_command_receipts_scope_tenant CHECK (
        (scope = 'tenant' AND tenant_id IS NOT NULL)
        OR (scope = 'business' AND tenant_id IS NULL)
    ),
    CONSTRAINT chk_business_command_receipts_kind CHECK (btrim(command_kind) <> '' AND char_length(command_kind) <= 128),
    CONSTRAINT chk_business_command_receipts_digest CHECK (request_digest ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_business_command_receipts_state CHECK (state IN ('PENDING', 'APPLIED', 'REJECTED')),
    CONSTRAINT chk_business_command_receipts_res_rev CHECK (result_revision IS NULL OR result_revision >= 1),
    CONSTRAINT chk_business_command_receipts_pending CHECK (state <> 'PENDING' OR transition_id IS NOT NULL)
);
CREATE INDEX idx_business_command_receipts_caller ON business_auth.command_receipts (caller_principal_id);
CREATE INDEX idx_business_command_receipts_transition
    ON business_auth.command_receipts (transition_id) WHERE transition_id IS NOT NULL;

CREATE TABLE business_auth.audit_events (
    id                   UUID        NOT NULL,
    occurred_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    correlation_id       UUID        NOT NULL,
    caller_id            TEXT        NULL,
    subject_principal_id UUID        NULL,
    actor_principal_id   UUID        NULL,
    operator_id          TEXT        NULL,
    reviewer_id          TEXT        NULL,
    action               TEXT        NOT NULL,
    scope                TEXT        NOT NULL,
    tenant_id            UUID        NULL,
    before_revision      BIGINT      NULL,
    after_revision       BIGINT      NULL,
    outcome              TEXT        NOT NULL,
    reason_code          TEXT        NOT NULL,
    evidence_ref         TEXT        NULL,
    details_json         JSONB       NOT NULL DEFAULT '{}'::jsonb,
    CONSTRAINT pk_business_audit_events PRIMARY KEY (id),
    CONSTRAINT chk_business_audit_events_action CHECK (btrim(action) <> '' AND char_length(action) <= 128),
    CONSTRAINT chk_business_audit_events_scope CHECK (scope IN ('business', 'tenant', 'installation')),
    CONSTRAINT chk_business_audit_events_before_rev CHECK (before_revision IS NULL OR before_revision >= 1),
    CONSTRAINT chk_business_audit_events_after_rev CHECK (after_revision IS NULL OR after_revision >= 1),
    CONSTRAINT chk_business_audit_events_outcome CHECK (
        outcome IN ('ALLOWED', 'DENIED', 'IMPAIRED', 'REPEATED', 'PENDING')
    ),
    CONSTRAINT chk_business_audit_events_reason CHECK (btrim(reason_code) <> '' AND char_length(reason_code) <= 128),
    CONSTRAINT chk_business_audit_events_details CHECK (jsonb_typeof(details_json) = 'object')
);
CREATE INDEX idx_business_audit_events_correlation ON business_auth.audit_events (correlation_id);
CREATE INDEX idx_business_audit_events_subject
    ON business_auth.audit_events (subject_principal_id) WHERE subject_principal_id IS NOT NULL;
CREATE INDEX idx_business_audit_events_occurred ON business_auth.audit_events (occurred_at);

-- ---------------------------------------------------------------------------
-- 6. Built-in seed: default tenant, singleton installation, and reserved
--    `business.admin` v1 with six administration permissions. Zero principals
--    and zero assignments are seeded (§A.3.4).
-- ---------------------------------------------------------------------------

INSERT INTO business_auth.tenants (id, code, display_name, is_default, status, revision)
VALUES (
    '00000000-0000-4000-8000-00000000b001',
    'default',
    'Default Tenant',
    TRUE,
    'ACTIVE',
    1
);

INSERT INTO business_auth.installation (
    singleton_key,
    installation_id,
    restore_epoch,
    authorization_revision,
    multi_tenant_enabled,
    default_tenant_id,
    setup_completed,
    setup_completed_at,
    service_state
)
VALUES (
    1,
    gen_random_uuid(),
    1,
    1,
    FALSE,
    '00000000-0000-4000-8000-00000000b001',
    FALSE,
    NULL,
    'ENABLED'
);

INSERT INTO business_auth.permissions (id, code, owner_workspace_id, delegable, privileged)
VALUES
    ('00000000-0000-4000-8000-00000000b201', 'providers.configure', '00000000-0000-4000-8000-00000000b000', FALSE, TRUE),
    ('00000000-0000-4000-8000-00000000b202', 'clients.manage',      '00000000-0000-4000-8000-00000000b000', FALSE, TRUE),
    ('00000000-0000-4000-8000-00000000b203', 'services.manage',     '00000000-0000-4000-8000-00000000b000', FALSE, TRUE),
    ('00000000-0000-4000-8000-00000000b204', 'principals.manage',   '00000000-0000-4000-8000-00000000b000', FALSE, TRUE),
    ('00000000-0000-4000-8000-00000000b205', 'tenants.manage',      '00000000-0000-4000-8000-00000000b000', FALSE, TRUE),
    ('00000000-0000-4000-8000-00000000b206', 'assignments.manage',  '00000000-0000-4000-8000-00000000b000', FALSE, TRUE);

INSERT INTO business_auth.permission_versions (
    permission_id, version, status, content_digest, content_json, delegable, privileged, released_at
)
VALUES
    (
        '00000000-0000-4000-8000-00000000b201', 1, 'RELEASED',
        '90a3e5509ac92c30ab702da2fc65eab43612ffe6ce90fae4047de48a69021b60',
        '{"code":"providers.configure","delegable":false,"privileged":true,"seeded":true,"version":1}'::jsonb,
        FALSE, TRUE, NOW()
    ),
    (
        '00000000-0000-4000-8000-00000000b202', 1, 'RELEASED',
        '5baf449138deb9859c254f87b42b2c13bcc57c30416d5633eb0729e41e509334',
        '{"code":"clients.manage","delegable":false,"privileged":true,"seeded":true,"version":1}'::jsonb,
        FALSE, TRUE, NOW()
    ),
    (
        '00000000-0000-4000-8000-00000000b203', 1, 'RELEASED',
        '5a4c367b2f409962f1b4a22d8de633444d5de5f69b5edfb322c8a59c78a95dd5',
        '{"code":"services.manage","delegable":false,"privileged":true,"seeded":true,"version":1}'::jsonb,
        FALSE, TRUE, NOW()
    ),
    (
        '00000000-0000-4000-8000-00000000b204', 1, 'RELEASED',
        '635d87ad52a1d8441428fc203b23f2d686761b5105b396fec93cd96afd37e847',
        '{"code":"principals.manage","delegable":false,"privileged":true,"seeded":true,"version":1}'::jsonb,
        FALSE, TRUE, NOW()
    ),
    (
        '00000000-0000-4000-8000-00000000b205', 1, 'RELEASED',
        'ca05f4f6bddd84a1e962d5d1e5925c05212ce80905d634b02ebeaffc66661ea7',
        '{"code":"tenants.manage","delegable":false,"privileged":true,"seeded":true,"version":1}'::jsonb,
        FALSE, TRUE, NOW()
    ),
    (
        '00000000-0000-4000-8000-00000000b206', 1, 'RELEASED',
        '3d99a8ae26f0ff420e5d037388e1c69d27151f1f29a158a0562bfd33f6310dad',
        '{"code":"assignments.manage","delegable":false,"privileged":true,"seeded":true,"version":1}'::jsonb,
        FALSE, TRUE, NOW()
    );

INSERT INTO business_auth.role_codes (code, namespace, role_id)
VALUES ('business.admin', 'standard', '00000000-0000-4000-8000-00000000b100');

INSERT INTO business_auth.standard_roles (id, code, owner_workspace_id, reserved)
VALUES (
    '00000000-0000-4000-8000-00000000b100',
    'business.admin',
    '00000000-0000-4000-8000-00000000b000',
    TRUE
);

INSERT INTO business_auth.standard_role_versions (role_id, version, status, content_digest, content_json, released_at)
VALUES (
    '00000000-0000-4000-8000-00000000b100',
    1,
    'RELEASED',
    '3ac7bb39a5982e4d1457e01c8e56f61c796fbbf7d1c12153bf7bf011a3dc39fb',
    '{"code":"business.admin","permissions":["assignments.manage","clients.manage","principals.manage","providers.configure","services.manage","tenants.manage"],"reserved":true,"seeded":true,"version":1}'::jsonb,
    NOW()
);

INSERT INTO business_auth.role_permissions (role_id, role_version, permission_id, permission_version)
VALUES
    ('00000000-0000-4000-8000-00000000b100', 1, '00000000-0000-4000-8000-00000000b201', 1),
    ('00000000-0000-4000-8000-00000000b100', 1, '00000000-0000-4000-8000-00000000b202', 1),
    ('00000000-0000-4000-8000-00000000b100', 1, '00000000-0000-4000-8000-00000000b203', 1),
    ('00000000-0000-4000-8000-00000000b100', 1, '00000000-0000-4000-8000-00000000b204', 1),
    ('00000000-0000-4000-8000-00000000b100', 1, '00000000-0000-4000-8000-00000000b205', 1),
    ('00000000-0000-4000-8000-00000000b100', 1, '00000000-0000-4000-8000-00000000b206', 1);

INSERT INTO business_auth.role_generations (
    role_namespace, role_id, per_role_generation, eviction_generation, standard_role_id, custom_role_id
)
VALUES (
    'standard', '00000000-0000-4000-8000-00000000b100', 1, 1, '00000000-0000-4000-8000-00000000b100', NULL
);

INSERT INTO business_auth.active_manifest (
    kind, definition_id, selected_version, authorization_revision,
    permission_id, permission_version, standard_role_id, standard_role_version, policy_id, policy_version
)
VALUES
    ('permission', '00000000-0000-4000-8000-00000000b201', 1, 1, '00000000-0000-4000-8000-00000000b201', 1, NULL, NULL, NULL, NULL),
    ('permission', '00000000-0000-4000-8000-00000000b202', 1, 1, '00000000-0000-4000-8000-00000000b202', 1, NULL, NULL, NULL, NULL),
    ('permission', '00000000-0000-4000-8000-00000000b203', 1, 1, '00000000-0000-4000-8000-00000000b203', 1, NULL, NULL, NULL, NULL),
    ('permission', '00000000-0000-4000-8000-00000000b204', 1, 1, '00000000-0000-4000-8000-00000000b204', 1, NULL, NULL, NULL, NULL),
    ('permission', '00000000-0000-4000-8000-00000000b205', 1, 1, '00000000-0000-4000-8000-00000000b205', 1, NULL, NULL, NULL, NULL),
    ('permission', '00000000-0000-4000-8000-00000000b206', 1, 1, '00000000-0000-4000-8000-00000000b206', 1, NULL, NULL, NULL, NULL),
    ('standard_role', '00000000-0000-4000-8000-00000000b100', 1, 1, NULL, NULL, '00000000-0000-4000-8000-00000000b100', 1, NULL, NULL);

-- ---------------------------------------------------------------------------
-- 7. Least-privilege lockdown for business_auth (mirrors V70)
-- ---------------------------------------------------------------------------

REVOKE ALL ON SCHEMA business_auth FROM PUBLIC, "${runtimeRole}";
GRANT USAGE ON SCHEMA business_auth TO "${runtimeRole}";

ALTER DEFAULT PRIVILEGES IN SCHEMA business_auth REVOKE ALL ON TABLES FROM PUBLIC, "${runtimeRole}";
ALTER DEFAULT PRIVILEGES IN SCHEMA business_auth REVOKE ALL ON SEQUENCES FROM PUBLIC, "${runtimeRole}";
ALTER DEFAULT PRIVILEGES IN SCHEMA business_auth REVOKE ALL ON ROUTINES FROM PUBLIC, "${runtimeRole}";

DO $grants$
DECLARE
    target record;
BEGIN
    FOR target IN
        SELECT c.relname AS name, c.relkind = 'S' AS is_sequence
          FROM pg_catalog.pg_class c
          JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname = 'business_auth'
           AND c.relkind IN ('r', 'p', 'v', 'm', 'f', 'S')
           AND NOT EXISTS (
               SELECT 1 FROM pg_catalog.pg_depend e
                WHERE e.classid = 'pg_catalog.pg_class'::regclass
                  AND e.objid = c.oid
                  AND e.deptype = 'e'
           )
    LOOP
        IF target.is_sequence THEN
            EXECUTE pg_catalog.format('REVOKE ALL ON SEQUENCE business_auth.%I FROM PUBLIC, "${runtimeRole}"', target.name);
            EXECUTE pg_catalog.format('GRANT USAGE, SELECT ON SEQUENCE business_auth.%I TO "${runtimeRole}"', target.name);
        ELSE
            EXECUTE pg_catalog.format('REVOKE ALL ON TABLE business_auth.%I FROM PUBLIC, "${runtimeRole}"', target.name);
            IF target.name <> 'flyway_schema_history' THEN
                EXECUTE pg_catalog.format(
                    'GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE business_auth.%I TO "${runtimeRole}"',
                    target.name
                );
            END IF;
        END IF;
    END LOOP;
END
$grants$;

ALTER DEFAULT PRIVILEGES IN SCHEMA business_auth GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO "${runtimeRole}";
ALTER DEFAULT PRIVILEGES IN SCHEMA business_auth GRANT USAGE, SELECT ON SEQUENCES TO "${runtimeRole}";
