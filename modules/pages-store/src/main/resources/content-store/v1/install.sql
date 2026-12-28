-- DP Pages managed content store v1 (PostgreSQL 16+).
-- Executed as the workspace migrator role, once per reserved binding, inside one transaction.
-- Supply validated quoted identifiers for contentSchema, readerRole and writerRole,
-- canonical lowercase UUIDs for workspaceId and bindingId, and 64-hex schemaChecksum.
BEGIN;

CREATE SCHEMA "${contentSchema}";
REVOKE ALL ON SCHEMA "${contentSchema}" FROM PUBLIC;
SET LOCAL search_path = pg_catalog, "${contentSchema}", pg_temp;

CREATE TABLE "${contentSchema}".content_store_state (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    workspace_id UUID NOT NULL,
    binding_id UUID NOT NULL,
    schema_version INTEGER NOT NULL CHECK (schema_version = 1),
    checksum TEXT NOT NULL CHECK (checksum ~ '^[0-9a-f]{64}$'),
    epoch BIGINT NOT NULL CHECK (epoch >= 0),
    committed_sequence BIGINT NOT NULL CHECK (committed_sequence >= 0)
);

INSERT INTO "${contentSchema}".content_store_state (
    singleton, workspace_id, binding_id, schema_version, checksum, epoch, committed_sequence
) VALUES (
    TRUE, '${workspaceId}'::uuid, '${bindingId}'::uuid, 1, '${schemaChecksum}', 0, 0
);

CREATE TABLE "${contentSchema}".content_records (
    id UUID PRIMARY KEY,
    site_id UUID NOT NULL,
    record_type TEXT NOT NULL CHECK (record_type <> ''),
    edit_revision BIGINT NOT NULL CHECK (edit_revision > 0),
    working_revision BIGINT NOT NULL CHECK (working_revision > 0),
    published_revision BIGINT CHECK (published_revision IS NULL OR published_revision > 0),
    published_slug TEXT CHECK (published_slug IS NULL OR published_slug <> ''),
    archived BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by TEXT NOT NULL CHECK (created_by <> ''),
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by TEXT NOT NULL CHECK (updated_by <> ''),
    CONSTRAINT chk_content_records_published CHECK ((published_revision IS NULL) = (published_slug IS NULL)),
    CONSTRAINT chk_content_records_archived_unpublished CHECK (NOT archived OR published_revision IS NULL)
);

CREATE UNIQUE INDEX uq_content_records_published_slug
    ON "${contentSchema}".content_records (site_id, record_type, published_slug)
    WHERE published_slug IS NOT NULL;

CREATE TABLE "${contentSchema}".content_record_revisions (
    record_id UUID NOT NULL REFERENCES "${contentSchema}".content_records (id),
    revision BIGINT NOT NULL CHECK (revision > 0),
    shape_id UUID NOT NULL,
    shape_version INTEGER NOT NULL CHECK (shape_version > 0),
    working_slug TEXT NOT NULL CHECK (working_slug <> ''),
    payload_json JSONB NOT NULL,
    author TEXT NOT NULL CHECK (author <> ''),
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (record_id, revision)
);

ALTER TABLE "${contentSchema}".content_records
    ADD CONSTRAINT fk_content_records_working
        FOREIGN KEY (id, working_revision)
        REFERENCES "${contentSchema}".content_record_revisions (record_id, revision)
        DEFERRABLE INITIALLY DEFERRED,
    ADD CONSTRAINT fk_content_records_published
        FOREIGN KEY (id, published_revision)
        REFERENCES "${contentSchema}".content_record_revisions (record_id, revision)
        DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE "${contentSchema}".published_content_records (
    record_id UUID PRIMARY KEY REFERENCES "${contentSchema}".content_records (id),
    site_id UUID NOT NULL,
    record_type TEXT NOT NULL CHECK (record_type <> ''),
    published_slug TEXT NOT NULL CHECK (published_slug <> ''),
    shape_id UUID NOT NULL,
    shape_version INTEGER NOT NULL CHECK (shape_version > 0),
    published_revision BIGINT NOT NULL CHECK (published_revision > 0),
    public_payload_json JSONB NOT NULL,
    UNIQUE (site_id, record_type, published_slug),
    FOREIGN KEY (record_id, published_revision)
        REFERENCES "${contentSchema}".content_record_revisions (record_id, revision)
);

CREATE TABLE "${contentSchema}".content_create_requests (
    binding_id UUID NOT NULL,
    site_id UUID NOT NULL,
    record_type TEXT NOT NULL CHECK (record_type <> ''),
    stable_actor TEXT NOT NULL CHECK (stable_actor <> ''),
    channel_actor_revision TEXT NOT NULL CHECK (channel_actor_revision <> ''),
    idempotency_key TEXT NOT NULL CHECK (idempotency_key <> ''),
    command_digest TEXT NOT NULL CHECK (command_digest ~ '^[0-9a-f]{64}$'),
    record_id UUID NOT NULL REFERENCES "${contentSchema}".content_records (id),
    original_revision BIGINT NOT NULL CHECK (original_revision > 0),
    CONSTRAINT uq_content_create_requests_key UNIQUE (
        binding_id, site_id, record_type, stable_actor, channel_actor_revision, idempotency_key
    )
);

CREATE TABLE "${contentSchema}".content_operations (
    operation_id UUID PRIMARY KEY,
    reserved_sequence BIGINT NOT NULL UNIQUE CHECK (reserved_sequence > 0),
    committed_epoch BIGINT NOT NULL CHECK (committed_epoch >= 0),
    outcome TEXT NOT NULL CHECK (outcome IN ('COMMITTED', 'CANCELLED', 'REFUSED')),
    audit_actor TEXT,
    client_id TEXT,
    delegated_actor TEXT,
    command_id TEXT UNIQUE,
    decision_id UUID UNIQUE,
    command_digest TEXT CHECK (command_digest IS NULL OR command_digest ~ '^[0-9a-f]{64}$'),
    record_id UUID REFERENCES "${contentSchema}".content_records (id),
    result_revision BIGINT CHECK (result_revision IS NULL OR (outcome = 'COMMITTED' AND result_revision > 0)),
    refusal_code TEXT CHECK (refusal_code IS NULL OR outcome = 'REFUSED'),
    receipt_ref UUID NOT NULL CHECK (receipt_ref = operation_id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE VIEW "${contentSchema}".published_content_view WITH (security_barrier = true) AS
SELECT record_id, site_id, record_type, published_slug, shape_id, shape_version,
       published_revision, public_payload_json
  FROM "${contentSchema}".published_content_records;

CREATE VIEW "${contentSchema}".workspace_marker_view WITH (security_barrier = true) AS
SELECT workspace_id, binding_id, schema_version, checksum, epoch, committed_sequence
  FROM "${contentSchema}".content_store_state;

CREATE FUNCTION "${contentSchema}".system_identifier() RETURNS TEXT
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $fn$
    SELECT system_identifier::text FROM pg_catalog.pg_control_system()
$fn$;

REVOKE ALL ON FUNCTION "${contentSchema}".system_identifier() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION "${contentSchema}".system_identifier() TO "${readerRole}", "${writerRole}";

REVOKE ALL ON ALL TABLES IN SCHEMA "${contentSchema}" FROM PUBLIC, "${readerRole}", "${writerRole}";
REVOKE CREATE ON SCHEMA public FROM PUBLIC, "${readerRole}", "${writerRole}";
GRANT USAGE ON SCHEMA "${contentSchema}" TO "${readerRole}", "${writerRole}";

GRANT SELECT ON "${contentSchema}".published_content_view, "${contentSchema}".workspace_marker_view
    TO "${readerRole}";

GRANT SELECT, UPDATE ON "${contentSchema}".content_store_state TO "${writerRole}";
GRANT SELECT, INSERT, UPDATE ON "${contentSchema}".content_records TO "${writerRole}";
GRANT SELECT, INSERT ON "${contentSchema}".content_record_revisions,
    "${contentSchema}".content_create_requests,
    "${contentSchema}".content_operations TO "${writerRole}";
GRANT SELECT, INSERT, UPDATE, DELETE ON "${contentSchema}".published_content_records TO "${writerRole}";
GRANT SELECT ON "${contentSchema}".published_content_view, "${contentSchema}".workspace_marker_view
    TO "${writerRole}";

COMMIT;
