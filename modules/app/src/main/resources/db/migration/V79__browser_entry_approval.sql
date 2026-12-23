-- =============================================================================
-- V79 — System approval of exact browser origins and returns, and System entry
-- bindings (#1338, implementation §2.4 and §11.0, metadata-db.md §4.96–§4.97)
--
-- Environment-local state in `public`, applied on both standalone and
-- Business-enabled installations. No DDL or foreign keys into `business_auth`.
--
-- A provider's approved_origins_json and approved_redirects_json (V77) keep their
-- meaning: outbound IdP discovery/JWKS hosts and the DP management callback.
-- Neither list grants an application entry. An entry needs one row here, approved
-- by a System super admin with management MFA under the provider's current trust
-- revision, and a separately authorized binding that references it.
--
-- Upgrade: every legacy client, redirect and provider binding is preserved and
-- starts with zero approvals and zero entries (reported as unapproved until a
-- person reviews it). Nothing is generated from either legacy list.
-- =============================================================================

ALTER TABLE public.auth_providers ADD COLUMN trust_revision BIGINT;
UPDATE public.auth_providers SET trust_revision = revision;
ALTER TABLE public.auth_providers
    ALTER COLUMN trust_revision SET DEFAULT 1,
    ALTER COLUMN trust_revision SET NOT NULL,
    ADD CONSTRAINT chk_auth_providers_trust_revision CHECK (trust_revision >= 1);

CREATE TABLE public.auth_entry_approvals (
    approval_id       UUID        NOT NULL,
    side              TEXT        NOT NULL,
    provider_id       UUID        NOT NULL,
    provider_revision BIGINT      NOT NULL,
    kind              TEXT        NOT NULL,
    origin            TEXT        NULL,
    redirect          TEXT        NOT NULL,
    state             TEXT        NOT NULL DEFAULT 'ACTIVE',
    approval_revision BIGINT      NOT NULL DEFAULT 1,
    actor_user_id     UUID        NOT NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    ended_at          TIMESTAMPTZ NULL,

    CONSTRAINT pk_auth_entry_approvals PRIMARY KEY (approval_id),
    -- The immutable tuple an entry binding references: side, kind, provider and the trust revision it was approved under.
    CONSTRAINT uq_auth_entry_approvals_tuple UNIQUE (approval_id, side, kind, provider_id, provider_revision),
    CONSTRAINT fk_auth_entry_approvals_provider FOREIGN KEY (provider_id)
        REFERENCES public.auth_providers (id) ON DELETE RESTRICT,
    CONSTRAINT fk_auth_entry_approvals_actor FOREIGN KEY (actor_user_id)
        REFERENCES public.users (id) ON DELETE RESTRICT,
    CONSTRAINT chk_auth_entry_approvals_side CHECK (side IN ('system', 'business')),
    CONSTRAINT chk_auth_entry_approvals_kind CHECK (kind IN ('browser', 'native')),
    CONSTRAINT chk_auth_entry_approvals_state CHECK (state IN ('ACTIVE', 'WITHDRAWN')),
    CONSTRAINT chk_auth_entry_approvals_revisions CHECK (provider_revision >= 1 AND approval_revision >= 1),
    -- A browser entry names one exact HTTPS origin (scheme, host, optional port; no path); a native entry has none.
    CONSTRAINT chk_auth_entry_approvals_origin CHECK (
        (kind = 'browser'
            AND origin IS NOT NULL
            AND char_length(origin) <= 512
            AND origin ~ '^https://[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:[0-9]{1,5})?$')
        OR (kind = 'native' AND origin IS NULL)
    ),
    -- Both kinds return to one exact HTTPS URI: no wildcard, no fragment, no whitespace.
    CONSTRAINT chk_auth_entry_approvals_redirect CHECK (
        char_length(redirect) <= 1024
        AND redirect ~ '^https://[^\s#*]+$'
    ),
    CONSTRAINT chk_auth_entry_approvals_ended CHECK (
        (state = 'ACTIVE' AND ended_at IS NULL)
        OR (state = 'WITHDRAWN' AND ended_at IS NOT NULL AND ended_at >= created_at)
    )
);

-- One live approval per exact pair under one trust revision; a native pair has no origin, so it has its own index.
CREATE UNIQUE INDEX uq_auth_entry_approvals_live_browser
    ON public.auth_entry_approvals (side, provider_id, provider_revision, kind, origin, redirect)
    WHERE state = 'ACTIVE' AND origin IS NOT NULL;

CREATE UNIQUE INDEX uq_auth_entry_approvals_live_native
    ON public.auth_entry_approvals (side, provider_id, provider_revision, kind, redirect)
    WHERE state = 'ACTIVE' AND origin IS NULL;

-- Keyset page of one provider's approvals by immutable id.
CREATE INDEX idx_auth_entry_approvals_provider
    ON public.auth_entry_approvals (provider_id, approval_id);

CREATE TABLE public.auth_system_entries (
    entry_id          UUID        NOT NULL,
    client_id         UUID        NOT NULL,
    client_revision   BIGINT      NOT NULL,
    approval_id       UUID        NOT NULL,
    approval_side     TEXT        NOT NULL DEFAULT 'system',
    approval_kind     TEXT        NOT NULL,
    approval_revision BIGINT      NOT NULL,
    provider_id       UUID        NOT NULL,
    provider_revision BIGINT      NOT NULL,
    audience          TEXT        NOT NULL,
    status            TEXT        NOT NULL DEFAULT 'ACTIVE',
    entry_revision    BIGINT      NOT NULL DEFAULT 1,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    ended_at          TIMESTAMPTZ NULL,

    -- client_id names a System OAuth client registration (#1239 adds the restrictive FK when its table exists).
    CONSTRAINT pk_auth_system_entries PRIMARY KEY (entry_id),
    CONSTRAINT fk_auth_system_entries_approval FOREIGN KEY (approval_id, approval_side, approval_kind, provider_id, provider_revision)
        REFERENCES public.auth_entry_approvals (approval_id, side, kind, provider_id, provider_revision) ON DELETE RESTRICT,
    CONSTRAINT fk_auth_system_entries_provider FOREIGN KEY (provider_id)
        REFERENCES public.auth_providers (id) ON DELETE RESTRICT,
    CONSTRAINT chk_auth_system_entries_side CHECK (approval_side = 'system'),
    CONSTRAINT chk_auth_system_entries_kind CHECK (approval_kind IN ('browser', 'native')),
    CONSTRAINT chk_auth_system_entries_audience CHECK (btrim(audience) <> '' AND char_length(audience) <= 512),
    CONSTRAINT chk_auth_system_entries_status CHECK (status IN ('ACTIVE', 'ENDED')),
    CONSTRAINT chk_auth_system_entries_revisions CHECK (
        client_revision >= 1 AND approval_revision >= 1 AND provider_revision >= 1 AND entry_revision >= 1
    ),
    CONSTRAINT chk_auth_system_entries_ended CHECK (
        (status = 'ACTIVE' AND ended_at IS NULL)
        OR (status = 'ENDED' AND ended_at IS NOT NULL AND ended_at >= created_at)
    )
);

CREATE UNIQUE INDEX uq_auth_system_entries_live
    ON public.auth_system_entries (client_id, approval_id, audience)
    WHERE status = 'ACTIVE';

CREATE INDEX idx_auth_system_entries_client
    ON public.auth_system_entries (client_id, status);

CREATE INDEX idx_auth_system_entries_approval
    ON public.auth_system_entries (approval_id, status);

-- An approval event names both the owning provider (provider_id) and the approval it changed (approval_id).
ALTER TABLE public.auth_registry_audit
    ADD COLUMN approval_id UUID NULL,
    ADD CONSTRAINT fk_auth_registry_audit_approval FOREIGN KEY (approval_id)
        REFERENCES public.auth_entry_approvals (approval_id) ON DELETE RESTRICT;

CREATE INDEX idx_auth_registry_audit_approval
    ON public.auth_registry_audit (approval_id)
    WHERE approval_id IS NOT NULL;

-- A System super admin may close one shared entry approval (`shared` / `entry_approval`), as it closes shared
-- upstream trust; no tenant- or workspace-scoped caller reaches either.
ALTER TABLE public.write_transitions
    DROP CONSTRAINT chk_write_transitions_authority;

ALTER TABLE public.write_transitions
    ADD CONSTRAINT chk_write_transitions_authority
        CHECK (
            (action IN ('grant.remove', 'authority.invalidate')
                AND authority_namespace IS NOT NULL AND authority_kind IS NOT NULL AND authority_id IS NOT NULL
                AND btrim(authority_namespace) <> '' AND octet_length(authority_namespace) <= 256
                AND authority_kind IN ('principal', 'grant', 'client', 'binding', 'upstream', 'entry_approval')
                AND btrim(authority_id) <> '' AND octet_length(authority_id) <= 512
                AND (action <> 'grant.remove' OR authority_kind = 'grant')
                AND (authority_namespace <> 'shared' OR authority_kind IN ('upstream', 'entry_approval'))
                AND (authority_kind <> 'entry_approval' OR authority_namespace = 'shared')
                AND (scope NOT IN ('tenant', 'workspace') OR authority_kind NOT IN ('upstream', 'entry_approval'))
                AND ((namespace <> 'system' AND namespace <> 'shared' AND authority_namespace = namespace)
                    OR (namespace = 'system'
                        AND (authority_namespace = 'system' OR (scope = 'system' AND authority_namespace = 'shared')))))
            OR (action NOT IN ('grant.remove', 'authority.invalidate')
                AND authority_namespace IS NULL AND authority_kind IS NULL AND authority_id IS NULL)
        );

-- Explicit least-privilege DML grants for the runtime login (#1236, V70). No physical delete: ended rows keep their id.
REVOKE ALL ON TABLE
    public.auth_entry_approvals,
    public.auth_system_entries
FROM PUBLIC, "${runtimeRole}";

GRANT SELECT, INSERT, UPDATE ON TABLE
    public.auth_entry_approvals,
    public.auth_system_entries
TO "${runtimeRole}";
