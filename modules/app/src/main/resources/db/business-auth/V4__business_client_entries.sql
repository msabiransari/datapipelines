-- =============================================================================
-- business_auth V4 — Applications and Business client entry bindings (#1338,
-- implementation §2.4, metadata-db.md §4B)
--
-- Applied ONLY when datapipelines.business.enabled=true, by the verified
-- migration login, after public V79 and Business V3.
--
-- An application is a stable local grouping keyed by the UUID of the client that
-- founded it. It grants nothing: no session, admission, allowance or role. An
-- entry binds one registered browser or native client, under one approved System
-- origin and return (public.auth_entry_approvals, side business), to one active
-- provider binding, one resource and an optional fixed tenant.
--
-- Upgrade: V2/V3 clients, redirects and provider bindings are kept as they are and
-- start with zero applications and zero entries; nothing is generated from them.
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

-- The installation id and the provider binding tuple become referenceable keys.
ALTER TABLE business_auth.installation
    ADD CONSTRAINT uq_business_installation_id UNIQUE (installation_id);

ALTER TABLE business_auth.provider_bindings
    ADD CONSTRAINT uq_business_provider_bindings_id_tuple UNIQUE (id, provider_id, client_id, audience);

CREATE TABLE business_auth.applications (
    installation_id    UUID        NOT NULL,
    app_key            UUID        NOT NULL,
    founding_client_id UUID        NOT NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_business_applications PRIMARY KEY (installation_id, app_key),
    CONSTRAINT fk_business_applications_installation FOREIGN KEY (installation_id)
        REFERENCES business_auth.installation (installation_id) ON DELETE RESTRICT,
    CONSTRAINT fk_business_applications_founding_client FOREIGN KEY (founding_client_id)
        REFERENCES business_auth.clients (id) ON DELETE RESTRICT,
    -- The app key is seeded once from the founding client's UUID and never changes; the founding client stays recorded.
    CONSTRAINT chk_business_applications_seed CHECK (app_key = founding_client_id)
);

CREATE TABLE business_auth.client_entries (
    entry_id                  UUID        NOT NULL,
    installation_id           UUID        NOT NULL,
    app_key                   UUID        NOT NULL,
    client_id                 UUID        NOT NULL,
    client_kind               TEXT        NOT NULL,
    client_revision           BIGINT      NOT NULL,
    provider_binding_id       UUID        NOT NULL,
    provider_binding_revision BIGINT      NOT NULL,
    approval_id               UUID        NOT NULL,
    approval_side             TEXT        NOT NULL DEFAULT 'business',
    approval_revision         BIGINT      NOT NULL,
    provider_id               UUID        NOT NULL,
    provider_revision         BIGINT      NOT NULL,
    audience                  TEXT        NOT NULL,
    fixed_tenant_id           UUID        NULL,
    status                    TEXT        NOT NULL DEFAULT 'ACTIVE',
    entry_revision            BIGINT      NOT NULL DEFAULT 1,
    created_at                TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    ended_at                  TIMESTAMPTZ NULL,

    CONSTRAINT pk_business_client_entries PRIMARY KEY (entry_id),
    CONSTRAINT fk_business_client_entries_application FOREIGN KEY (installation_id, app_key)
        REFERENCES business_auth.applications (installation_id, app_key) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_business_client_entries_client FOREIGN KEY (client_id, client_kind)
        REFERENCES business_auth.clients (id, kind) ON DELETE RESTRICT,
    -- The binding row named by id is the exact (provider, client, resource) the entry carries.
    CONSTRAINT fk_business_client_entries_binding FOREIGN KEY (provider_binding_id, provider_id, client_id, audience)
        REFERENCES business_auth.provider_bindings (id, provider_id, client_id, audience) ON DELETE RESTRICT,
    -- The approval is a Business-side approval of the client's own kind under the provider trust revision pinned here.
    CONSTRAINT fk_business_client_entries_approval FOREIGN KEY (approval_id, approval_side, client_kind, provider_id, provider_revision)
        REFERENCES public.auth_entry_approvals (approval_id, side, kind, provider_id, provider_revision) ON DELETE RESTRICT,
    CONSTRAINT fk_business_client_entries_tenant FOREIGN KEY (fixed_tenant_id)
        REFERENCES business_auth.tenants (id) ON DELETE RESTRICT,
    CONSTRAINT chk_business_client_entries_side CHECK (approval_side = 'business'),
    CONSTRAINT chk_business_client_entries_kind CHECK (client_kind IN ('browser', 'native')),
    CONSTRAINT chk_business_client_entries_audience CHECK (btrim(audience) <> '' AND char_length(audience) <= 512),
    CONSTRAINT chk_business_client_entries_status CHECK (status IN ('ACTIVE', 'ENDED')),
    CONSTRAINT chk_business_client_entries_revisions CHECK (
        client_revision >= 1 AND provider_binding_revision >= 1 AND approval_revision >= 1
        AND provider_revision >= 1 AND entry_revision >= 1
    ),
    CONSTRAINT chk_business_client_entries_ended CHECK (
        (status = 'ACTIVE' AND ended_at IS NULL)
        OR (status = 'ENDED' AND ended_at IS NOT NULL AND ended_at >= created_at)
    )
);

-- One live binding per exact client, approval, resource and tenant constraint (a missing tenant is its own constraint).
CREATE UNIQUE INDEX uq_business_client_entries_live_chooser
    ON business_auth.client_entries (client_id, approval_id, audience)
    WHERE status = 'ACTIVE' AND fixed_tenant_id IS NULL;

CREATE UNIQUE INDEX uq_business_client_entries_live_fixed
    ON business_auth.client_entries (client_id, approval_id, audience, fixed_tenant_id)
    WHERE status = 'ACTIVE' AND fixed_tenant_id IS NOT NULL;

CREATE INDEX idx_business_client_entries_client
    ON business_auth.client_entries (client_id, entry_id);

CREATE INDEX idx_business_client_entries_approval
    ON business_auth.client_entries (approval_id, status);

CREATE INDEX idx_business_client_entries_app
    ON business_auth.client_entries (installation_id, app_key, status);

REVOKE ALL ON TABLE
    business_auth.applications,
    business_auth.client_entries
FROM PUBLIC, "${runtimeRole}";

-- No physical delete: an ended entry keeps its id and history; an application outlives its founding client.
GRANT SELECT, INSERT ON TABLE business_auth.applications TO "${runtimeRole}";
-- The entry writer locks the parent row (SELECT ... FOR UPDATE needs an UPDATE privilege). The only grant is the key
-- column, and no value change can pass: the key must equal the founding client column, which the runtime cannot set,
-- and every entry references the key with ON DELETE/UPDATE RESTRICT.
GRANT UPDATE (app_key) ON TABLE business_auth.applications TO "${runtimeRole}";

GRANT SELECT, INSERT, UPDATE ON TABLE business_auth.client_entries TO "${runtimeRole}";
