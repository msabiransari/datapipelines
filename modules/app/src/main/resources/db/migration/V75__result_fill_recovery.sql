-- =============================================================================
-- V75 — coordinated reusable result fills and their recovery (#1289, dp-auth-phase-2 §9, R02b)
--
-- The primary's own record of who computes a reusable result, who waits for it, what became of it, and what may
-- never be served again. Redis holds the bytes and a pointer; none of it is proof. V74's
-- execution_result_references stays the only binding from an execution to its content.
--
-- result_restore_state   one row: which installation, restore epoch and cache namespace this database speaks for.
-- result_fill_heads      one row per shared result; every transition of that result locks it.
-- result_fill_attempts   one computation: its lease, its fixed deadline, its fill and its immutable outcome.
-- result_waiters         one row per execution that waits for an attempt, written with the execution's own row.
-- result_purge_targets   what each fill was computed from or for, registered before the computation starts.
-- result_purge_markers   fills that were removed for good. Independent of Redis, attempts and executions.
--
-- Digests, scope and target hashes are stored here and nowhere else that is readable: no row, parameter or SQL text.
-- Environment-local rows in public under V70's DML grants; no triggers.
--
-- Down path (documented in docs/metadata-db.md §7.13, not shipped): stop admissions, drain every PRODUCING and
-- PUBLISHING attempt, keep the latest purge markers, let every REUSABLE reference expire, then drop the six tables.
-- =============================================================================

CREATE TABLE public.result_restore_state (
    singleton       BOOLEAN PRIMARY KEY DEFAULT TRUE,
    installation_id UUID    NOT NULL,
    restore_epoch   BIGINT  NOT NULL,
    namespace_id    UUID    NOT NULL,
    mode            TEXT    NOT NULL,

    CONSTRAINT chk_result_restore_state_singleton CHECK (singleton),
    CONSTRAINT chk_result_restore_state_epoch CHECK (restore_epoch >= 1),
    CONSTRAINT chk_result_restore_state_mode CHECK (mode IN ('READY', 'QUARANTINED'))
);

CREATE TABLE public.result_fill_heads (
    restore_epoch       BIGINT NOT NULL,
    digest              BYTEA  NOT NULL,
    fence               BIGINT NOT NULL DEFAULT 0,
    eviction_generation BIGINT NOT NULL DEFAULT 1,
    current_attempt_id  UUID   NULL,

    PRIMARY KEY (restore_epoch, digest),
    CONSTRAINT chk_result_fill_heads_digest_len CHECK (octet_length(digest) = 32),
    CONSTRAINT chk_result_fill_heads_counters CHECK (restore_epoch >= 1 AND fence >= 0 AND eviction_generation >= 1)
);

CREATE TABLE public.result_fill_attempts (
    attempt_id          UUID        PRIMARY KEY,
    restore_epoch       BIGINT      NOT NULL,
    namespace_id        UUID        NOT NULL,
    digest              BYTEA       NOT NULL,
    workspace_id        UUID        NOT NULL,
    scope_hash          BYTEA       NOT NULL,
    fill_id             UUID        NOT NULL,
    fence               BIGINT      NOT NULL,
    eviction_generation BIGINT      NOT NULL,
    owner_id            UUID        NOT NULL,
    lease_until         TIMESTAMPTZ NOT NULL,
    deadline            TIMESTAMPTZ NOT NULL,
    retry_count         INTEGER     NOT NULL DEFAULT 0,
    state               TEXT        NOT NULL DEFAULT 'PRODUCING',
    expires_at          TIMESTAMPTZ NULL,
    failure_code        TEXT        NULL,
    retain_until        TIMESTAMPTZ NOT NULL,

    CONSTRAINT uq_result_fill_attempts_fill UNIQUE (fill_id),
    CONSTRAINT uq_result_fill_attempts_fence UNIQUE (restore_epoch, digest, fence),
    CONSTRAINT chk_result_fill_attempts_hash_len
        CHECK (octet_length(digest) = 32 AND octet_length(scope_hash) = 32),
    CONSTRAINT chk_result_fill_attempts_counters
        CHECK (restore_epoch >= 1 AND fence >= 1 AND eviction_generation >= 1),
    CONSTRAINT chk_result_fill_attempts_lease CHECK (lease_until <= deadline),
    CONSTRAINT chk_result_fill_attempts_retry CHECK (retry_count IN (0, 1)),
    CONSTRAINT chk_result_fill_attempts_state
        CHECK (state IN ('PRODUCING', 'PUBLISHING', 'SUCCEEDED', 'FAILED', 'SUPERSEDED')),
    CONSTRAINT chk_result_fill_attempts_expiry
        CHECK ((state IN ('PUBLISHING', 'SUCCEEDED')) = (expires_at IS NOT NULL)),
    CONSTRAINT chk_result_fill_attempts_failure
        CHECK (
            (state IN ('FAILED', 'SUPERSEDED')) = (failure_code IS NOT NULL)
            AND (failure_code IS NULL OR failure_code ~ '^[a-z][a-z0-9_.]{0,119}(:[a-z_]{1,40})?$')
        )
);

CREATE UNIQUE INDEX uq_result_fill_attempts_active
    ON public.result_fill_attempts (restore_epoch, digest)
    WHERE state IN ('PRODUCING', 'PUBLISHING');
CREATE INDEX idx_result_fill_attempts_lease ON public.result_fill_attempts (state, lease_until);
CREATE INDEX idx_result_fill_attempts_retain ON public.result_fill_attempts (retain_until);
CREATE INDEX idx_result_fill_attempts_scope ON public.result_fill_attempts (workspace_id, scope_hash);

CREATE TABLE public.result_waiters (
    execution_id          UUID        PRIMARY KEY
        REFERENCES public.pipeline_executions (execution_id) ON DELETE CASCADE,
    attempt_id            UUID        NOT NULL
        REFERENCES public.result_fill_attempts (attempt_id) ON DELETE RESTRICT,
    min_eviction_generation BIGINT    NOT NULL,
    original_context_json JSONB       NOT NULL,
    deadline              TIMESTAMPTZ NOT NULL,
    heartbeat_at          TIMESTAMPTZ NOT NULL,
    state                 TEXT        NOT NULL DEFAULT 'WAITING',
    failure_code          TEXT        NULL,
    retain_until          TIMESTAMPTZ NOT NULL,

    CONSTRAINT chk_result_waiters_context CHECK (jsonb_typeof(original_context_json) = 'object'),
    CONSTRAINT chk_result_waiters_generation CHECK (min_eviction_generation >= 1),
    CONSTRAINT chk_result_waiters_state CHECK (state IN ('WAITING', 'BOUND', 'FAILED', 'CANCELLED')),
    CONSTRAINT chk_result_waiters_failure
        CHECK (
            (state = 'FAILED') = (failure_code IS NOT NULL)
            AND (failure_code IS NULL OR failure_code ~ '^[a-z][a-z0-9_.]{0,119}(:[a-z_]{1,40})?$')
        )
);

CREATE INDEX idx_result_waiters_attempt ON public.result_waiters (attempt_id, state);
CREATE INDEX idx_result_waiters_deadline ON public.result_waiters (state, deadline);
CREATE INDEX idx_result_waiters_retain ON public.result_waiters (retain_until);

CREATE TABLE public.result_purge_targets (
    workspace_id UUID        NOT NULL,
    target_hash  BYTEA       NOT NULL,
    fill_id      UUID        NOT NULL,
    attempt_id   UUID        NOT NULL
        REFERENCES public.result_fill_attempts (attempt_id) ON DELETE RESTRICT,
    retain_until TIMESTAMPTZ NOT NULL,

    PRIMARY KEY (workspace_id, target_hash, fill_id),
    CONSTRAINT chk_result_purge_targets_hash_len CHECK (octet_length(target_hash) = 32)
);

CREATE INDEX idx_result_purge_targets_fill ON public.result_purge_targets (fill_id);
CREATE INDEX idx_result_purge_targets_attempt ON public.result_purge_targets (attempt_id);
CREATE INDEX idx_result_purge_targets_retain ON public.result_purge_targets (retain_until);

CREATE TABLE public.result_purge_markers (
    fill_id       UUID        PRIMARY KEY,
    restore_epoch BIGINT      NOT NULL,
    purged_at     TIMESTAMPTZ NOT NULL,
    retain_until  TIMESTAMPTZ NOT NULL,
    reason        TEXT        NOT NULL,

    CONSTRAINT chk_result_purge_markers_epoch CHECK (restore_epoch >= 1),
    CONSTRAINT chk_result_purge_markers_reason CHECK (reason IN ('PRIVACY', 'RETENTION'))
);

CREATE INDEX idx_result_purge_markers_retain ON public.result_purge_markers (retain_until);

-- Explicit least-privilege DML grants for the runtime login (#1236, V70).
REVOKE ALL ON TABLE
    public.result_restore_state,
    public.result_fill_heads,
    public.result_fill_attempts,
    public.result_waiters,
    public.result_purge_targets,
    public.result_purge_markers
FROM PUBLIC, "${runtimeRole}";

GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
    public.result_restore_state,
    public.result_fill_heads,
    public.result_fill_attempts,
    public.result_waiters,
    public.result_purge_targets,
    public.result_purge_markers
TO "${runtimeRole}";
