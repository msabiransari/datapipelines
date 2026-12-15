-- =============================================================================
-- V72 — write admission and revocation fences (#1285, dp-auth-phase-2 §7)
--
-- Generic environment-local coordination rows in public under V70's privilege
-- split (no Business schema, assignments, or context service yet; customer_auth
-- remains empty). No triggers (V53 lake catalog remains the only trigger set).
--
-- Down path (documented in docs/metadata-db.md §7.10, not shipped): close
-- admissions, reconcile all admitted decision IDs against authoritative writers,
-- take matched checkpoints, disable incompatible binaries, and retain closed
-- rights. Never run a destructive down migration while live decision IDs exist.
-- =============================================================================

CREATE TABLE public.write_fences (
    fence_key     BYTEA   PRIMARY KEY,
    epoch         BIGINT  NOT NULL DEFAULT 1,
    closed        BOOLEAN NOT NULL DEFAULT FALSE,
    transition_id UUID    NULL,

    CONSTRAINT chk_write_fences_key_len
        CHECK (octet_length(fence_key) = 32),
    CONSTRAINT chk_write_fences_epoch
        CHECK (epoch >= 1),
    CONSTRAINT chk_write_fences_closed_transition
        CHECK ((closed AND transition_id IS NOT NULL) OR (NOT closed AND transition_id IS NULL))
);

CREATE TABLE public.write_admissions (
    decision_id           UUID        PRIMARY KEY,
    command_id            BYTEA       NOT NULL,
    command_digest        BYTEA       NOT NULL,
    admitted_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deadline_at           TIMESTAMPTZ NOT NULL,
    state                 TEXT        NOT NULL DEFAULT 'admitted',
    receipt_ref           UUID        NULL,
    settled_at            TIMESTAMPTZ NULL,
    caller_kind           TEXT        NOT NULL,
    caller_id             TEXT        NOT NULL,
    client_id             TEXT        NOT NULL,
    subject_id            TEXT        NOT NULL,
    subject_kind          TEXT        NOT NULL,
    acting                BOOLEAN     NOT NULL DEFAULT FALSE,
    actor_id              TEXT        NULL,
    channel               TEXT        NOT NULL,
    audience              TEXT        NOT NULL,
    scope                 TEXT        NOT NULL,
    tenant_id             TEXT        NULL,
    workspace_id          TEXT        NULL,
    resource_workspace_id TEXT        NOT NULL,
    datasource_id         TEXT        NOT NULL,
    operation_id          TEXT        NOT NULL,
    resource_id           TEXT        NOT NULL,
    policy_id             TEXT        NOT NULL,
    role_id               TEXT        NOT NULL,
    action                TEXT        NOT NULL,
    version               INTEGER     NOT NULL,
    resource_version      INTEGER     NOT NULL,
    policy_version        INTEGER     NOT NULL,
    grant_revision        BIGINT      NOT NULL,
    sid                   UUID        NULL,
    session_revision      BIGINT      NULL,
    context_revision      BIGINT      NULL,

    CONSTRAINT uq_write_admissions_command_id UNIQUE (command_id),
    CONSTRAINT chk_write_admissions_command_id_len
        CHECK (octet_length(command_id) = 32),
    CONSTRAINT chk_write_admissions_command_digest_len
        CHECK (octet_length(command_digest) = 32),
    CONSTRAINT chk_write_admissions_deadline
        CHECK (deadline_at > admitted_at),
    CONSTRAINT chk_write_admissions_state
        CHECK (state IN ('admitted', 'committed', 'refused', 'cancelled')),
    CONSTRAINT chk_write_admissions_settlement
        CHECK (
            (state = 'admitted' AND receipt_ref IS NULL AND settled_at IS NULL)
            OR (state IN ('committed', 'refused') AND receipt_ref IS NOT NULL AND settled_at IS NOT NULL)
            OR (state = 'cancelled' AND receipt_ref IS NULL AND settled_at IS NOT NULL)
        ),
    CONSTRAINT chk_write_admissions_caller_kind
        CHECK (caller_kind IN ('human', 'delegated', 'service', 'automation', 'promotion_peer', 'maintenance')),
    CONSTRAINT chk_write_admissions_subject_kind
        CHECK (subject_kind IN ('human', 'service')),
    CONSTRAINT chk_write_admissions_acting
        CHECK (
            (acting AND actor_id IS NOT NULL AND btrim(actor_id) <> '' AND actor_id <> subject_id
                AND subject_kind = 'human' AND caller_kind IN ('human', 'delegated'))
            OR (NOT acting AND actor_id IS NULL)
        ),
    CONSTRAINT chk_write_admissions_caller_subject
        CHECK (
            (caller_kind = 'human' AND subject_kind = 'human'
                AND ((acting AND caller_id = actor_id) OR (NOT acting AND caller_id = subject_id)))
            OR (caller_kind = 'delegated' AND subject_kind = 'human'
                AND caller_id <> subject_id AND (actor_id IS NULL OR caller_id <> actor_id))
            OR (caller_kind IN ('service', 'automation', 'promotion_peer', 'maintenance')
                AND subject_kind = 'service' AND caller_id = subject_id)
        ),
    CONSTRAINT chk_write_admissions_channel
        CHECK (channel IN ('screen', 'rest', 'mcp', 'agent', 'job', 'peer', 'internal', 'protocol')),
    CONSTRAINT chk_write_admissions_scope
        CHECK (scope IN ('system', 'workspace', 'business', 'tenant')),
    CONSTRAINT chk_write_admissions_scope_targets
        CHECK (
            (scope = 'tenant' AND tenant_id IS NOT NULL AND btrim(tenant_id) <> '' AND workspace_id IS NULL)
            OR (scope = 'workspace' AND workspace_id IS NOT NULL AND btrim(workspace_id) <> '' AND tenant_id IS NULL)
            OR (scope IN ('business', 'system') AND tenant_id IS NULL AND workspace_id IS NULL)
        ),
    CONSTRAINT chk_write_admissions_session
        CHECK (
            (subject_kind = 'human'
                AND sid IS NOT NULL
                AND session_revision IS NOT NULL AND session_revision >= 1
                AND context_revision IS NOT NULL AND context_revision >= 1)
            OR (subject_kind = 'service'
                AND sid IS NULL AND session_revision IS NULL AND context_revision IS NULL)
        ),
    CONSTRAINT chk_write_admissions_versions
        CHECK (version >= 1 AND resource_version >= 1 AND policy_version >= 1 AND grant_revision >= 1),
    CONSTRAINT chk_write_admissions_nonblank
        CHECK (
            btrim(caller_id) <> ''
            AND btrim(client_id) <> ''
            AND btrim(subject_id) <> ''
            AND btrim(audience) <> ''
            AND btrim(resource_workspace_id) <> ''
            AND btrim(datasource_id) <> ''
            AND btrim(operation_id) <> ''
            AND btrim(resource_id) <> ''
            AND btrim(policy_id) <> ''
            AND btrim(role_id) <> ''
            AND btrim(action) <> ''
        )
);

CREATE INDEX idx_write_admissions_admitted
    ON public.write_admissions (admitted_at, decision_id)
    WHERE state = 'admitted';

CREATE TABLE public.write_admission_fences (
    decision_id UUID   NOT NULL REFERENCES public.write_admissions(decision_id) ON DELETE RESTRICT,
    fence_key   BYTEA  NOT NULL REFERENCES public.write_fences(fence_key) ON DELETE RESTRICT,
    epoch       BIGINT NOT NULL,

    PRIMARY KEY (decision_id, fence_key),
    CONSTRAINT chk_write_admission_fences_key_len
        CHECK (octet_length(fence_key) = 32),
    CONSTRAINT chk_write_admission_fences_epoch
        CHECK (epoch >= 1)
);

CREATE INDEX idx_write_admission_fences_fence
    ON public.write_admission_fences (fence_key, decision_id);

-- Explicit least-privilege DML grants for the runtime login (#1236, V70).
REVOKE ALL ON TABLE
    public.write_fences,
    public.write_admissions,
    public.write_admission_fences
FROM PUBLIC, "${runtimeRole}";

GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
    public.write_fences,
    public.write_admissions,
    public.write_admission_fences
TO "${runtimeRole}";
