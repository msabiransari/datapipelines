-- =============================================================================
-- V76 — durable promotion transport, receipts and staged versions (#1291, P01b)
--
-- Four environment-local tables in public under V70's runtime DML grants (no triggers):
--   promotion_send            sender-side durable operation state, submission token, saved step pushes, receipts and revision.
--   promotion_receive         receiver-side operation binding to authenticated peer, plan digest, next expected step and terminal stop.
--   promotion_receipt         receiver-side immutable per-step receipt bytes referenced by (workspace_id, operation_id, step_id).
--   promotion_staged_version  receiver-side inert staged portable definitions separate from ordinary runtime version tables.
--
-- No new lifecycle status on ordinary version tables and no DRAFT/RELEASED status CHECK on promotion_staged_version.
-- Down path (documented in docs/metadata-db.md §7.14, not shipped): close promotion, reconcile in-flight sends/receives,
-- drop the four tables in reverse dependency order and restore a compatible application and metadata checkpoint together.
-- =============================================================================

CREATE TABLE public.promotion_send (
    workspace_id        UUID        NOT NULL REFERENCES public.workspaces (id) ON DELETE CASCADE,
    operation_id        UUID        NOT NULL,
    submission_id       UUID        NOT NULL,
    actor_id            UUID        NOT NULL REFERENCES public.users (id) ON DELETE RESTRICT,
    target_identity     TEXT        NOT NULL,
    selected_roots_json JSONB       NOT NULL,
    plan_sha256         TEXT        NOT NULL,
    step_pushes_json    JSONB       NOT NULL,
    receipts_json       JSONB       NOT NULL,
    plan_summary_json   JSONB       NOT NULL,
    next_step           INTEGER     NOT NULL,
    pending_step        INTEGER     NULL,
    pending_intent      TEXT        NULL,
    status              TEXT        NOT NULL,
    revision            BIGINT      NOT NULL DEFAULT 1,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    PRIMARY KEY (workspace_id, operation_id),
    CONSTRAINT uq_promotion_send_submission UNIQUE (workspace_id, submission_id),
    CONSTRAINT chk_promotion_send_target_nonblank CHECK (length(trim(target_identity)) > 0),
    CONSTRAINT chk_promotion_send_plan_sha256 CHECK (plan_sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_promotion_send_next_step CHECK (next_step >= 1),
    CONSTRAINT chk_promotion_send_pending_pair CHECK (
        (pending_step IS NULL) = (pending_intent IS NULL)
        AND (pending_step IS NULL OR (pending_step >= 1 AND pending_intent IN ('send', 'settle')))
    ),
    CONSTRAINT chk_promotion_send_status CHECK (status IN ('running', 'paused', 'stopped', 'unknown', 'complete')),
    CONSTRAINT chk_promotion_send_revision CHECK (revision >= 1),
    CONSTRAINT chk_promotion_send_json_types CHECK (
        jsonb_typeof(selected_roots_json) = 'object'
        AND jsonb_typeof(step_pushes_json) = 'array'
        AND jsonb_typeof(receipts_json) = 'object'
        AND jsonb_typeof(plan_summary_json) = 'object'
    )
);

CREATE INDEX idx_promotion_send_actor_status
    ON public.promotion_send (workspace_id, actor_id, status, updated_at DESC);

CREATE TABLE public.promotion_receive (
    workspace_id           UUID        NOT NULL REFERENCES public.workspaces (id) ON DELETE CASCADE,
    operation_id           UUID        NOT NULL,
    peer_actor_id          UUID        NOT NULL REFERENCES public.users (id) ON DELETE RESTRICT,
    peer_key_id            TEXT        NOT NULL,
    target_deployment      TEXT        NOT NULL,
    plan_sha256            TEXT        NOT NULL,
    next_expected_step     INTEGER     NOT NULL DEFAULT 1,
    stopped_step           INTEGER     NULL,
    stopped_payload_sha256 TEXT        NULL,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    PRIMARY KEY (workspace_id, operation_id),
    CONSTRAINT chk_promotion_receive_peer_key CHECK (length(trim(peer_key_id)) > 0),
    CONSTRAINT chk_promotion_receive_deployment CHECK (length(trim(target_deployment)) > 0),
    CONSTRAINT chk_promotion_receive_plan_sha256 CHECK (plan_sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_promotion_receive_next_step CHECK (next_expected_step >= 1),
    CONSTRAINT chk_promotion_receive_stopped_pair CHECK (
        (stopped_step IS NULL) = (stopped_payload_sha256 IS NULL)
        AND (
            stopped_step IS NULL
            OR (stopped_step = next_expected_step AND stopped_payload_sha256 ~ '^[0-9a-f]{64}$')
        )
    )
);

CREATE TABLE public.promotion_receipt (
    workspace_id   UUID        NOT NULL,
    operation_id   UUID        NOT NULL,
    step_id        INTEGER     NOT NULL,
    family         TEXT        NOT NULL,
    format_version INTEGER     NOT NULL,
    payload_sha256 TEXT        NOT NULL,
    receipt_bytes  BYTEA       NOT NULL,
    committed_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    PRIMARY KEY (workspace_id, operation_id, step_id),
    FOREIGN KEY (workspace_id, operation_id)
        REFERENCES public.promotion_receive (workspace_id, operation_id) ON DELETE RESTRICT,
    CONSTRAINT chk_promotion_receipt_step_id CHECK (step_id >= 1),
    CONSTRAINT chk_promotion_receipt_family CHECK (family ~ '^[a-z][a-z0-9_]{0,63}$'),
    CONSTRAINT chk_promotion_receipt_format_version CHECK (format_version >= 1),
    CONSTRAINT chk_promotion_receipt_payload_sha256 CHECK (payload_sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_promotion_receipt_bytes CHECK (octet_length(receipt_bytes) > 0)
);

CREATE TABLE public.promotion_staged_version (
    workspace_id            UUID        NOT NULL REFERENCES public.workspaces (id) ON DELETE CASCADE,
    family                  TEXT        NOT NULL,
    canonical_identity      TEXT        NOT NULL,
    logical_name            TEXT        NOT NULL,
    display_name            TEXT        NOT NULL,
    version                 INTEGER     NOT NULL,
    portable_bytes          BYTEA       NOT NULL,
    body_hash               TEXT        NOT NULL,
    format_version          INTEGER     NOT NULL,
    pins_json               JSONB       NOT NULL,
    local_requirements_json JSONB       NOT NULL,
    impact_facts_json       JSONB       NOT NULL,
    source_operation_id     UUID        NOT NULL,
    source_step_id          INTEGER     NOT NULL,
    staged_at               TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    PRIMARY KEY (workspace_id, family, canonical_identity, version),
    CONSTRAINT fk_promotion_staged_version_receipt
        FOREIGN KEY (workspace_id, source_operation_id, source_step_id)
        REFERENCES public.promotion_receipt (workspace_id, operation_id, step_id)
        ON DELETE RESTRICT DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT chk_promotion_staged_family CHECK (family ~ '^[a-z][a-z0-9_]{0,63}$'),
    CONSTRAINT chk_promotion_staged_identity CHECK (length(canonical_identity) > 0),
    CONSTRAINT chk_promotion_staged_name CHECK (length(logical_name) > 0),
    CONSTRAINT chk_promotion_staged_version CHECK (version >= 1),
    CONSTRAINT chk_promotion_staged_bytes CHECK (octet_length(portable_bytes) > 0),
    CONSTRAINT chk_promotion_staged_body_hash CHECK (body_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_promotion_staged_format_version CHECK (format_version >= 1),
    CONSTRAINT chk_promotion_staged_step_id CHECK (source_step_id >= 1),
    CONSTRAINT chk_promotion_staged_json_types CHECK (
        jsonb_typeof(pins_json) = 'array'
        AND jsonb_typeof(local_requirements_json) = 'array'
        AND jsonb_typeof(impact_facts_json) = 'object'
    )
);

CREATE INDEX idx_promotion_staged_lookup
    ON public.promotion_staged_version (workspace_id, family, canonical_identity);
CREATE INDEX idx_promotion_staged_name
    ON public.promotion_staged_version (workspace_id, family, logical_name);
CREATE INDEX idx_promotion_staged_operation
    ON public.promotion_staged_version (workspace_id, source_operation_id, source_step_id);

-- Explicit least-privilege DML grants for the runtime login (#1236, V70).
REVOKE ALL ON TABLE
    public.promotion_send,
    public.promotion_receive,
    public.promotion_receipt,
    public.promotion_staged_version
FROM PUBLIC, "${runtimeRole}";

GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
    public.promotion_send,
    public.promotion_receive,
    public.promotion_receipt,
    public.promotion_staged_version
TO "${runtimeRole}";
