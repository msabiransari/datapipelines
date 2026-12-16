-- =============================================================================
-- V74 — durable result references (#1288, dp-auth-phase-2 §9, R02a)
--
-- Binds one execution to the exact stored content its caller result is served
-- from, with the authorization and route pins the run was started under. The row
-- is written in the same statement that marks the execution SUCCESS, so a reader
-- never sees a success whose content is unknown.
--
-- pipeline_executions.result_reference_required marks an execution admitted by a
-- binary that writes references. Only a row without the mark (every row that
-- exists before this migration) may be read through its own UUID locator; a
-- marked row without a binding is never reinterpreted as a legacy one.
--
-- Environment-local rows in public under V70's DML grants; no triggers, no copied
-- result rows, no change to any Redis byte.
--
-- Down path (documented in docs/metadata-db.md §7.12, not shipped): close
-- admissions, let every reference expire, then drop the table and the columns.
-- Never revert a reader while an unexpired REUSABLE reference exists.
-- =============================================================================

ALTER TABLE public.pipeline_executions
    ADD COLUMN result_reference_required BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN result_access_json JSONB NULL,
    ADD CONSTRAINT chk_executions_result_access_json
        CHECK (result_access_json IS NULL OR jsonb_typeof(result_access_json) = 'object');

CREATE TABLE public.execution_result_references (
    execution_id      UUID        PRIMARY KEY
        REFERENCES public.pipeline_executions (execution_id) ON DELETE CASCADE,
    kind              TEXT        NOT NULL,
    locator           TEXT        NOT NULL,
    fill_id           UUID        NULL,
    caller_id         UUID        NOT NULL,
    actor_id          UUID        NOT NULL,
    workspace_id      UUID        NOT NULL,
    audience          TEXT        NOT NULL,
    method            TEXT        NOT NULL,
    normalized_route  TEXT        NOT NULL,
    operation_id      TEXT        NOT NULL,
    operation_version INTEGER     NOT NULL,
    resource_json     JSONB       NOT NULL,
    scope_json        JSONB       NOT NULL,
    revisions_json    JSONB       NOT NULL,
    attribution_json  JSONB       NOT NULL,
    expires_at        TIMESTAMPTZ NOT NULL,
    bound_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_execution_result_references_kind
        CHECK (kind IN ('EXECUTION_SPECIFIC', 'REUSABLE')),
    CONSTRAINT chk_execution_result_references_locator
        CHECK (
            (kind = 'EXECUTION_SPECIFIC' AND fill_id IS NULL
                AND locator = 'dp:result:' || execution_id::text)
            OR (kind = 'REUSABLE' AND fill_id IS NOT NULL
                AND locator ~ '^dp:cache:[{][0-9a-f]{64}[}]:[0-9a-f-]{36}$'
                AND right(locator, 36) = fill_id::text)
        ),
    CONSTRAINT chk_execution_result_references_audience
        CHECK (audience IN ('workspace', 'endpoint')),
    CONSTRAINT chk_execution_result_references_version
        CHECK (operation_version >= 0),
    CONSTRAINT chk_execution_result_references_nonblank
        CHECK (btrim(method) <> '' AND btrim(normalized_route) <> '' AND btrim(operation_id) <> ''),
    CONSTRAINT chk_execution_result_references_json
        CHECK (
            jsonb_typeof(resource_json) = 'object' AND jsonb_typeof(scope_json) = 'object'
            AND jsonb_typeof(revisions_json) = 'object' AND jsonb_typeof(attribution_json) = 'object'
        )
);

CREATE INDEX idx_execution_result_references_expiry
    ON public.execution_result_references (expires_at);
