-- Private design history. Keep the permanent name and next version even after the last draft is purged.
-- The current pointer is independent of any installation's exposure.
CREATE TABLE public.shapes (
    id               UUID NOT NULL,
    workspace_id     UUID NOT NULL,
    name             TEXT NOT NULL,
    current_version  INTEGER,
    revision         BIGINT NOT NULL DEFAULT 1,
    next_version     BIGINT NOT NULL DEFAULT 1,
    CONSTRAINT pk_shapes PRIMARY KEY (id),
    CONSTRAINT fk_shapes_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces (id),
    CONSTRAINT uq_shapes_workspace_name UNIQUE (workspace_id, name),
    CONSTRAINT uq_shapes_workspace_id UNIQUE (workspace_id, id),
    CONSTRAINT chk_shapes_name CHECK (btrim(name) <> ''),
    CONSTRAINT chk_shapes_revision CHECK (revision >= 1 AND next_version >= 1)
);

CREATE TABLE public.shape_versions (
    workspace_id     UUID NOT NULL,
    object_id        UUID NOT NULL,
    version          INTEGER NOT NULL,
    status           TEXT NOT NULL,
    schema_format    INTEGER NOT NULL,
    body_json        JSONB NOT NULL,
    body_hash        TEXT NOT NULL,
    pins_json        JSONB NOT NULL,
    requirements_json JSONB NOT NULL,
    created_by       UUID NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_by       UUID,
    updated_at       TIMESTAMPTZ,
    released_at      TIMESTAMPTZ,
    released_by      UUID,
    discarded_at     TIMESTAMPTZ,
    discarded_by     UUID,
    CONSTRAINT pk_shape_versions PRIMARY KEY (object_id, version),
    CONSTRAINT uq_shape_versions_scope UNIQUE (workspace_id, object_id, version),
    CONSTRAINT fk_shape_versions_identity FOREIGN KEY (workspace_id, object_id)
        REFERENCES public.shapes (workspace_id, id),
    CONSTRAINT chk_shape_versions_version CHECK (version > 0),
    CONSTRAINT chk_shape_versions_status CHECK (status IN ('DRAFT', 'RELEASED', 'DISCARDED')),
    CONSTRAINT chk_shape_versions_release CHECK ((status = 'DRAFT') = (released_at IS NULL)),
    CONSTRAINT chk_shape_versions_discard CHECK ((status = 'DISCARDED') = (discarded_at IS NOT NULL)),
    CONSTRAINT chk_shape_versions_format CHECK (schema_format = 1),
    CONSTRAINT chk_shape_versions_body CHECK (jsonb_typeof(body_json) = 'object'),
    CONSTRAINT chk_shape_versions_hash CHECK (body_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_shape_versions_pins CHECK (jsonb_typeof(pins_json) = 'array'),
    CONSTRAINT chk_shape_versions_requirements CHECK (jsonb_typeof(requirements_json) = 'array')
);

CREATE UNIQUE INDEX uq_shape_versions_draft ON public.shape_versions (workspace_id, object_id) WHERE status = 'DRAFT';

ALTER TABLE public.shapes ADD CONSTRAINT fk_shapes_current
    FOREIGN KEY (workspace_id, id, current_version) REFERENCES public.shape_versions (workspace_id, object_id, version);

CREATE TABLE public.pages (
    id               UUID NOT NULL,
    workspace_id     UUID NOT NULL,
    name             TEXT NOT NULL,
    current_version  INTEGER,
    revision         BIGINT NOT NULL DEFAULT 1,
    next_version     BIGINT NOT NULL DEFAULT 1,
    CONSTRAINT pk_pages PRIMARY KEY (id),
    CONSTRAINT fk_pages_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces (id),
    CONSTRAINT uq_pages_workspace_name UNIQUE (workspace_id, name),
    CONSTRAINT uq_pages_workspace_id UNIQUE (workspace_id, id),
    CONSTRAINT chk_pages_name CHECK (btrim(name) <> ''),
    CONSTRAINT chk_pages_revision CHECK (revision >= 1 AND next_version >= 1)
);

CREATE TABLE public.page_versions (
    workspace_id     UUID NOT NULL,
    object_id        UUID NOT NULL,
    version          INTEGER NOT NULL,
    status           TEXT NOT NULL,
    schema_format    INTEGER NOT NULL,
    body_json        JSONB NOT NULL,
    body_hash        TEXT NOT NULL,
    pins_json        JSONB NOT NULL,
    requirements_json JSONB NOT NULL,
    created_by       UUID NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_by       UUID,
    updated_at       TIMESTAMPTZ,
    released_at      TIMESTAMPTZ,
    released_by      UUID,
    discarded_at     TIMESTAMPTZ,
    discarded_by     UUID,
    CONSTRAINT pk_page_versions PRIMARY KEY (object_id, version),
    CONSTRAINT uq_page_versions_scope UNIQUE (workspace_id, object_id, version),
    CONSTRAINT fk_page_versions_identity FOREIGN KEY (workspace_id, object_id)
        REFERENCES public.pages (workspace_id, id),
    CONSTRAINT chk_page_versions_version CHECK (version > 0),
    CONSTRAINT chk_page_versions_status CHECK (status IN ('DRAFT', 'RELEASED', 'DISCARDED')),
    CONSTRAINT chk_page_versions_release CHECK ((status = 'DRAFT') = (released_at IS NULL)),
    CONSTRAINT chk_page_versions_discard CHECK ((status = 'DISCARDED') = (discarded_at IS NOT NULL)),
    CONSTRAINT chk_page_versions_format CHECK (
        schema_format = CASE WHEN jsonb_typeof(body_json -> 'demo') = 'object' THEN 2 ELSE 1 END
    ),
    CONSTRAINT chk_page_versions_body CHECK (jsonb_typeof(body_json) = 'object'),
    CONSTRAINT chk_page_versions_hash CHECK (body_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_page_versions_pins CHECK (jsonb_typeof(pins_json) = 'array'),
    CONSTRAINT chk_page_versions_requirements CHECK (jsonb_typeof(requirements_json) = 'array')
);

CREATE UNIQUE INDEX uq_page_versions_draft ON public.page_versions (workspace_id, object_id) WHERE status = 'DRAFT';

ALTER TABLE public.pages ADD CONSTRAINT fk_pages_current
    FOREIGN KEY (workspace_id, id, current_version) REFERENCES public.page_versions (workspace_id, object_id, version);

REVOKE ALL PRIVILEGES ON TABLE public.pages, public.shapes, public.page_versions, public.shape_versions
    FROM PUBLIC, "${runtimeRole}";
GRANT SELECT, INSERT, UPDATE ON TABLE public.pages, public.shapes TO "${runtimeRole}";
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.page_versions, public.shape_versions TO "${runtimeRole}";
