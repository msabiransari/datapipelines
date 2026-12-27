-- Environment-local Pages state. Rehearsal rollback drops these tables in reverse
-- dependency order only on a disposable copy. Never discard enrolled history.
CREATE TABLE public.site_content_stores (
    workspace_id UUID PRIMARY KEY REFERENCES public.workspaces (id),
    binding_id UUID NOT NULL UNIQUE,
    database_identity TEXT NOT NULL,
    schema_name TEXT NOT NULL,
    schema_level INTEGER NOT NULL,
    reader_envelope BYTEA NOT NULL,
    writer_envelope BYTEA NOT NULL,
    credential_generation BIGINT NOT NULL,
    epoch BIGINT NOT NULL,
    retired_at TIMESTAMPTZ,
    UNIQUE (workspace_id, binding_id),
    UNIQUE (database_identity, schema_name),
    CONSTRAINT chk_site_content_stores_generation CHECK (credential_generation > 0 AND epoch >= 0 AND schema_level > 0)
);

CREATE TABLE public.sites (
    id UUID PRIMARY KEY,
    workspace_id UUID NOT NULL REFERENCES public.workspaces (id),
    name TEXT NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    revision BIGINT NOT NULL,
    policies_json JSONB NOT NULL,
    branding_json JSONB NOT NULL,
    binding_id UUID,
    UNIQUE (workspace_id, name),
    UNIQUE (workspace_id, id),
    FOREIGN KEY (workspace_id, binding_id) REFERENCES public.site_content_stores (workspace_id, binding_id),
    CONSTRAINT chk_sites_revision CHECK (revision > 0)
);

CREATE TABLE public.site_origins (
    workspace_id UUID NOT NULL,
    site_id UUID NOT NULL,
    authority TEXT PRIMARY KEY,
    FOREIGN KEY (workspace_id, site_id) REFERENCES public.sites (workspace_id, id),
    CONSTRAINT chk_site_origins_authority CHECK (authority <> '' AND authority = lower(btrim(authority)))
);

CREATE INDEX idx_site_origins_site ON public.site_origins (workspace_id, site_id);

CREATE TABLE public.site_routes (
    workspace_id UUID NOT NULL,
    site_id UUID NOT NULL,
    page_id UUID NOT NULL,
    exposed_version INTEGER NOT NULL,
    route TEXT NOT NULL,
    skeleton TEXT NOT NULL,
    active BOOLEAN NOT NULL,
    PRIMARY KEY (site_id, page_id),
    UNIQUE (site_id, page_id, exposed_version),
    FOREIGN KEY (workspace_id, site_id) REFERENCES public.sites (workspace_id, id),
    FOREIGN KEY (workspace_id, page_id, exposed_version) REFERENCES public.page_versions (workspace_id, object_id, version)
);

CREATE UNIQUE INDEX uq_site_routes_active ON public.site_routes (site_id, skeleton) WHERE active;
CREATE INDEX idx_site_routes_page ON public.site_routes (workspace_id, page_id, exposed_version);

CREATE TABLE public.site_editor_shapes (
    workspace_id UUID NOT NULL,
    site_id UUID NOT NULL,
    editor_type TEXT NOT NULL,
    shape_id UUID NOT NULL,
    shape_version INTEGER NOT NULL,
    PRIMARY KEY (site_id, editor_type),
    FOREIGN KEY (workspace_id, site_id) REFERENCES public.sites (workspace_id, id),
    FOREIGN KEY (workspace_id, shape_id, shape_version) REFERENCES public.shape_versions (workspace_id, object_id, version)
);

CREATE TABLE public.site_static_sizes (
    site_id UUID NOT NULL,
    page_id UUID NOT NULL,
    exposed_version INTEGER NOT NULL,
    input_digest TEXT NOT NULL,
    byte_count BIGINT,
    overflow BOOLEAN NOT NULL,
    PRIMARY KEY (site_id, page_id, exposed_version, input_digest),
    FOREIGN KEY (site_id, page_id, exposed_version)
        REFERENCES public.site_routes (site_id, page_id, exposed_version) ON DELETE CASCADE,
    CONSTRAINT chk_site_static_sizes_digest CHECK (input_digest ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_site_static_sizes_result CHECK (overflow = (byte_count IS NULL) AND byte_count >= 0)
);

CREATE TABLE public.site_assets (
    site_id UUID NOT NULL REFERENCES public.sites (id),
    asset_hash TEXT NOT NULL,
    media_type TEXT NOT NULL,
    bytes BYTEA NOT NULL,
    byte_count BIGINT NOT NULL,
    PRIMARY KEY (site_id, asset_hash),
    CONSTRAINT chk_site_assets_bytes CHECK (byte_count = octet_length(bytes) AND asset_hash = encode(sha256(bytes), 'hex'))
);

CREATE TABLE public.site_release_assets (
    site_id UUID NOT NULL,
    asset_hash TEXT NOT NULL,
    page_id UUID,
    exposed_version INTEGER,
    branding_revision BIGINT,
    FOREIGN KEY (site_id, asset_hash) REFERENCES public.site_assets (site_id, asset_hash),
    FOREIGN KEY (site_id, page_id, exposed_version) REFERENCES public.site_routes (site_id, page_id, exposed_version),
    CONSTRAINT uq_site_release_assets_owner UNIQUE NULLS NOT DISTINCT (site_id, asset_hash, page_id, exposed_version, branding_revision),
    CONSTRAINT chk_site_release_assets_owner CHECK (
        (page_id IS NULL) = (exposed_version IS NULL) AND (page_id IS NULL) <> (branding_revision IS NULL)
    )
);

CREATE TABLE public.site_exposure_grants (
    workspace_id UUID NOT NULL,
    site_id UUID NOT NULL,
    grant_id UUID NOT NULL,
    sources_json JSONB NOT NULL,
    binding_id UUID,
    shape_id UUID NOT NULL,
    shape_version INTEGER NOT NULL,
    fields_json JSONB NOT NULL,
    pipeline_pin_json JSONB,
    predicate_json JSONB NOT NULL,
    audience TEXT NOT NULL,
    enabled BOOLEAN NOT NULL,
    revision BIGINT NOT NULL,
    PRIMARY KEY (site_id, grant_id),
    FOREIGN KEY (workspace_id, site_id) REFERENCES public.sites (workspace_id, id),
    FOREIGN KEY (workspace_id, binding_id) REFERENCES public.site_content_stores (workspace_id, binding_id),
    FOREIGN KEY (workspace_id, shape_id, shape_version) REFERENCES public.shape_versions (workspace_id, object_id, version),
    CONSTRAINT chk_site_exposure_grants_revision CHECK (revision > 0)
);

CREATE TABLE public.site_continuity (
    workspace_id UUID PRIMARY KEY REFERENCES public.workspaces (id),
    installation_id UUID NOT NULL,
    committed_sequence BIGINT NOT NULL,
    metadata_epoch BIGINT NOT NULL,
    binding_id UUID,
    binding_generation BIGINT,
    FOREIGN KEY (workspace_id, binding_id) REFERENCES public.site_content_stores (workspace_id, binding_id),
    CONSTRAINT chk_site_continuity_binding CHECK ((binding_id IS NULL) = (binding_generation IS NULL) AND binding_generation > 0),
    CONSTRAINT chk_site_continuity_marker CHECK (committed_sequence >= 0 AND metadata_epoch >= 0)
);

CREATE TABLE public.site_operations (
    workspace_id UUID NOT NULL REFERENCES public.site_continuity (workspace_id),
    operation_id UUID NOT NULL,
    reserved_sequence BIGINT NOT NULL,
    status TEXT NOT NULL,
    receipt_json JSONB NOT NULL,
    resulting_site_revision BIGINT,
    PRIMARY KEY (workspace_id, operation_id),
    UNIQUE (workspace_id, reserved_sequence),
    CONSTRAINT chk_site_operations_sequence CHECK (reserved_sequence > 0),
    CONSTRAINT chk_site_operations_status CHECK (status IN ('CANCELLED', 'COMMITTED', 'REFUSED')),
    CONSTRAINT chk_site_operations_revision CHECK (
        resulting_site_revision IS NULL OR (status = 'COMMITTED' AND resulting_site_revision > 0)
    )
);

REVOKE ALL ON TABLE public.sites, public.site_content_stores, public.site_continuity, public.site_operations,
    public.site_origins, public.site_routes, public.site_editor_shapes, public.site_static_sizes, public.site_assets,
    public.site_release_assets, public.site_exposure_grants FROM PUBLIC, "${runtimeRole}";
GRANT SELECT, INSERT, UPDATE ON TABLE public.sites, public.site_content_stores, public.site_continuity TO "${runtimeRole}";
GRANT SELECT, INSERT ON TABLE public.site_operations TO "${runtimeRole}";
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.site_origins, public.site_routes, public.site_editor_shapes,
    public.site_static_sizes, public.site_assets, public.site_release_assets, public.site_exposure_grants TO "${runtimeRole}";
