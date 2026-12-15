-- =============================================================================
-- V73 — write recovery and access transitions (#1286, dp-auth-phase-2 §7, F02b)
--
-- Generic environment-local coordination rows in public under V70's privilege
-- split, next to V72's admission ledger. No Business schema, no triggers;
-- customer_auth stays empty and business_auth belongs to #1292.
--
--   write_transitions           one closed access transition (switch, acting,
--                               logout, grant/authority removal, reduction)
--   write_transition_fences     the fences it closed (or joined) and their epoch
--   write_transition_decisions  the exact unsettled decisions it waits for
--   write_recovery_work         the persistent primary queue of admitted
--                               decisions the recovery worker must settle
--   write_restore_holds         one row per writer datasource ever held after
--                               a restore; active until paired evidence
--   write_hold_permits          decision-linked commit-window permits held
--                               across irreversible writer COMMITs; never
--                               auto-expired by clock time
--
-- Existing admitted rows are seeded into the work queue here; the worker's
-- bounded repair pass adds any row missed later. Only a proven terminal
-- outcome removes a work row; transitions, fences, decisions and restore
-- holds are never deleted (docs/metadata-db.md §7.11 is the down path).
-- =============================================================================

CREATE TABLE public.write_transitions (
    transition_id         UUID        PRIMARY KEY,
    command_id            BYTEA       NOT NULL,
    command_digest        BYTEA       NOT NULL,
    caller_kind           TEXT        NOT NULL,
    caller_id             TEXT        NOT NULL,
    client_id             TEXT        NOT NULL,
    subject_id            TEXT        NOT NULL,
    action                TEXT        NOT NULL,
    namespace             TEXT        NOT NULL,
    scope                 TEXT        NOT NULL,
    target_ref            TEXT        NOT NULL,
    actor_id              TEXT        NULL,
    tenant_id             TEXT        NULL,
    workspace_id          TEXT        NULL,
    sid                   UUID        NULL,
    target_pins_json      JSONB       NOT NULL,
    original_proof_digest BYTEA       NOT NULL,
    proof_kind            TEXT        NOT NULL,
    proof_digest          BYTEA       NOT NULL,
    proof_expires_at      TIMESTAMPTZ NOT NULL,
    expected_revision     BIGINT      NOT NULL,
    pending_revision      BIGINT      NOT NULL,
    active_revision       BIGINT      NOT NULL,
    state                 TEXT        NOT NULL DEFAULT 'pending',
    created_at            TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    completed_at          TIMESTAMPTZ NULL,
    exchanged_at          TIMESTAMPTZ NULL,
    -- The acting session's own fence, created by the completed acting start its credential is exchanged for.
    provisioned_fence_key BYTEA       NULL REFERENCES public.write_fences(fence_key) ON DELETE RESTRICT,
    -- The authority an administrator's removal or invalidation closed.
    authority_namespace   TEXT        NULL,
    authority_kind        TEXT        NULL,
    authority_id          TEXT        NULL,

    CONSTRAINT uq_write_transitions_command_id UNIQUE (command_id),
    CONSTRAINT uq_write_transitions_proof_digest UNIQUE (proof_digest),
    CONSTRAINT chk_write_transitions_digest_len
        CHECK (
            octet_length(command_id) = 32
            AND octet_length(command_digest) = 32
            AND octet_length(original_proof_digest) = 32
            AND octet_length(proof_digest) = 32
        ),
    CONSTRAINT chk_write_transitions_caller_kind
        CHECK (caller_kind IN ('human', 'delegated', 'service', 'automation', 'promotion_peer', 'maintenance')),
    CONSTRAINT chk_write_transitions_action
        CHECK (action IN (
            'context.select', 'acting.start', 'acting.end', 'session.logout',
            'grant.remove', 'authority.invalidate', 'access.reduce'
        )),
    CONSTRAINT chk_write_transitions_scope
        CHECK (scope IN ('system', 'workspace', 'business', 'tenant')),
    CONSTRAINT chk_write_transitions_scope_targets
        CHECK (
            (scope = 'tenant' AND tenant_id IS NOT NULL AND btrim(tenant_id) <> '' AND workspace_id IS NULL)
            OR (scope = 'workspace' AND workspace_id IS NOT NULL AND btrim(workspace_id) <> '' AND tenant_id IS NULL)
            OR (scope IN ('business', 'system') AND tenant_id IS NULL AND workspace_id IS NULL)
        ),
    CONSTRAINT chk_write_transitions_caller_subject
        CHECK (
            (caller_kind = 'human'
                AND ((actor_id IS NOT NULL AND caller_id = actor_id) OR (actor_id IS NULL AND caller_id = subject_id)))
            OR (caller_kind = 'delegated'
                AND caller_id <> subject_id AND (actor_id IS NULL OR caller_id <> actor_id))
            OR (caller_kind IN ('service', 'automation', 'promotion_peer', 'maintenance')
                AND caller_id = subject_id AND actor_id IS NULL)
        ),
    CONSTRAINT chk_write_transitions_actor
        CHECK (actor_id IS NULL OR (btrim(actor_id) <> '' AND actor_id <> subject_id)),
    CONSTRAINT chk_write_transitions_proof_kind
        CHECK (
            (proof_kind = 'browser'
                AND action IN ('context.select', 'acting.start', 'acting.end', 'session.logout')
                AND sid IS NOT NULL AND caller_kind IN ('human', 'delegated'))
            OR (proof_kind = 'admin'
                AND action IN ('grant.remove', 'authority.invalidate', 'access.reduce')
                AND caller_kind = 'human')
        ),
    CONSTRAINT chk_write_transitions_proof_expiry
        CHECK (proof_expires_at > created_at AND proof_expires_at <= created_at + INTERVAL '5 minutes'),
    CONSTRAINT chk_write_transitions_pins
        CHECK (
            jsonb_typeof(target_pins_json) = 'object'
            AND target_pins_json ->> 'v' = '1'
            AND target_pins_json ->> 'action' = action
            AND octet_length(target_pins_json::text) <= 16384
        ),
    CONSTRAINT chk_write_transitions_revisions
        CHECK (
            expected_revision >= 1
            AND pending_revision = expected_revision + 1
            AND ((state = 'completed' AND active_revision = pending_revision)
                OR (state <> 'completed' AND active_revision = expected_revision))
        ),
    CONSTRAINT chk_write_transitions_state
        CHECK (state IN ('pending', 'completed', 'terminated', 'failed')),
    CONSTRAINT chk_write_transitions_terminal_time
        CHECK (
            (state = 'pending' AND completed_at IS NULL)
            OR (state <> 'pending' AND completed_at IS NOT NULL AND completed_at >= created_at)
        ),
    CONSTRAINT chk_write_transitions_exchange
        CHECK (
            exchanged_at IS NULL
            OR (state = 'completed' AND action IN ('context.select', 'acting.start')
                AND proof_kind = 'browser' AND exchanged_at >= completed_at)
        ),
    CONSTRAINT chk_write_transitions_provisioned_fence
        CHECK (
            (provisioned_fence_key IS NULL OR octet_length(provisioned_fence_key) = 32)
            AND ((state = 'completed' AND action = 'acting.start' AND provisioned_fence_key IS NOT NULL)
                OR ((state <> 'completed' OR action <> 'acting.start') AND provisioned_fence_key IS NULL))
        ),
    -- An authority is closed in the caller's own namespace; only an instance-scoped System caller reaches 'shared' (upstream only).
    CONSTRAINT chk_write_transitions_authority
        CHECK (
            (action IN ('grant.remove', 'authority.invalidate')
                AND authority_namespace IS NOT NULL AND authority_kind IS NOT NULL AND authority_id IS NOT NULL
                AND btrim(authority_namespace) <> '' AND octet_length(authority_namespace) <= 256
                AND authority_kind IN ('principal', 'grant', 'client', 'binding', 'upstream')
                AND btrim(authority_id) <> '' AND octet_length(authority_id) <= 512
                AND (action <> 'grant.remove' OR authority_kind = 'grant')
                AND (authority_namespace <> 'shared' OR authority_kind = 'upstream')
                AND (scope NOT IN ('tenant', 'workspace') OR authority_kind <> 'upstream')
                AND ((namespace <> 'system' AND namespace <> 'shared' AND authority_namespace = namespace)
                    OR (namespace = 'system'
                        AND (authority_namespace = 'system' OR (scope = 'system' AND authority_namespace = 'shared')))))
            OR (action NOT IN ('grant.remove', 'authority.invalidate')
                AND authority_namespace IS NULL AND authority_kind IS NULL AND authority_id IS NULL)
        ),
    CONSTRAINT chk_write_transitions_nonblank
        CHECK (
            btrim(caller_id) <> ''
            AND btrim(client_id) <> ''
            AND btrim(subject_id) <> ''
            AND btrim(namespace) <> ''
            AND btrim(target_ref) <> ''
            AND octet_length(caller_id) <= 256
            AND octet_length(client_id) <= 256
            AND octet_length(subject_id) <= 256
            AND octet_length(namespace) <= 256
            AND octet_length(target_ref) <= 512
        )
);

CREATE INDEX idx_write_transitions_pending
    ON public.write_transitions (created_at, transition_id)
    WHERE state = 'pending';

CREATE TABLE public.write_transition_fences (
    transition_id  UUID   NOT NULL REFERENCES public.write_transitions(transition_id) ON DELETE RESTRICT,
    fence_key      BYTEA  NOT NULL REFERENCES public.write_fences(fence_key) ON DELETE RESTRICT,
    advanced_epoch BIGINT NOT NULL,

    PRIMARY KEY (transition_id, fence_key),
    CONSTRAINT chk_write_transition_fences_key_len
        CHECK (octet_length(fence_key) = 32),
    CONSTRAINT chk_write_transition_fences_epoch
        CHECK (advanced_epoch >= 2)
);

CREATE INDEX idx_write_transition_fences_fence
    ON public.write_transition_fences (fence_key, transition_id);

CREATE TABLE public.write_transition_decisions (
    transition_id UUID NOT NULL REFERENCES public.write_transitions(transition_id) ON DELETE RESTRICT,
    decision_id   UUID NOT NULL REFERENCES public.write_admissions(decision_id) ON DELETE RESTRICT,

    PRIMARY KEY (transition_id, decision_id)
);

CREATE INDEX idx_write_transition_decisions_decision
    ON public.write_transition_decisions (decision_id, transition_id);

CREATE TABLE public.write_recovery_work (
    decision_id     UUID        PRIMARY KEY REFERENCES public.write_admissions(decision_id) ON DELETE RESTRICT,
    datasource_id   TEXT        NOT NULL,
    next_attempt_at TIMESTAMPTZ NOT NULL,
    attempts        INTEGER     NOT NULL DEFAULT 0,
    lease_id        UUID        NULL,
    lease_until     TIMESTAMPTZ NULL,

    CONSTRAINT chk_write_recovery_work_datasource
        CHECK (btrim(datasource_id) <> '' AND octet_length(datasource_id) <= 256),
    CONSTRAINT chk_write_recovery_work_attempts
        CHECK (attempts >= 0 AND attempts <= 1000000),
    CONSTRAINT chk_write_recovery_work_lease
        CHECK ((lease_id IS NULL AND lease_until IS NULL) OR (lease_id IS NOT NULL AND lease_until IS NOT NULL))
);

CREATE INDEX idx_write_recovery_work_due
    ON public.write_recovery_work (datasource_id, next_attempt_at, decision_id);

-- A held writer datasource blocks activation, writes, replays and cancellations on every replica and after a restart.
CREATE TABLE public.write_restore_holds (
    datasource_id          TEXT        PRIMARY KEY,
    active                 BOOLEAN     NOT NULL DEFAULT TRUE,
    hold_epoch             BIGINT      NOT NULL DEFAULT 1,
    reason                 TEXT        NOT NULL,
    held_at                TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    reactivated_at         TIMESTAMPTZ NULL,
    metadata_checkpoint_at TIMESTAMPTZ NULL,
    writer_checkpoint_at   TIMESTAMPTZ NULL,
    key_pin_sha256         TEXT        NULL,

    CONSTRAINT chk_write_restore_holds_datasource
        CHECK (btrim(datasource_id) <> '' AND octet_length(datasource_id) <= 256),
    CONSTRAINT chk_write_restore_holds_epoch
        CHECK (hold_epoch >= 1),
    CONSTRAINT chk_write_restore_holds_reason
        CHECK (btrim(reason) <> '' AND octet_length(reason) <= 256),
    CONSTRAINT chk_write_restore_holds_state
        CHECK (
            (active AND reactivated_at IS NULL AND metadata_checkpoint_at IS NULL
                AND writer_checkpoint_at IS NULL AND key_pin_sha256 IS NULL)
            OR (NOT active AND reactivated_at IS NOT NULL AND reactivated_at >= held_at
                AND metadata_checkpoint_at IS NOT NULL AND writer_checkpoint_at IS NOT NULL
                AND writer_checkpoint_at >= metadata_checkpoint_at
                AND key_pin_sha256 IS NOT NULL AND octet_length(key_pin_sha256) = 64)
        )
);

-- Decision-linked commit-window permits acquired immediately before irreversible writer COMMITs (#1286 D1).
-- Never auto-expired by clock time; deleted only on confirmed completion/rollback, verified terminal writer receipt,
-- or explicit paired-checkpoint reconciliation during hold release.
CREATE TABLE public.write_hold_permits (
    permit_id      UUID        PRIMARY KEY,
    datasource_id  TEXT        NOT NULL,
    decision_id    UUID        NOT NULL,
    command_digest BYTEA       NOT NULL,
    operation_kind TEXT        NOT NULL,
    hold_epoch     BIGINT      NOT NULL,
    state          TEXT        NOT NULL DEFAULT 'in_flight',
    acquired_at    TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    deadline_at    TIMESTAMPTZ NOT NULL,
    quiesced_at    TIMESTAMPTZ NULL,

    CONSTRAINT chk_write_hold_permits_datasource
        CHECK (btrim(datasource_id) <> '' AND octet_length(datasource_id) <= 256),
    CONSTRAINT chk_write_hold_permits_digest_len
        CHECK (octet_length(command_digest) = 32),
    CONSTRAINT chk_write_hold_permits_kind
        CHECK (operation_kind IN ('write', 'cancel')),
    CONSTRAINT chk_write_hold_permits_epoch
        CHECK (hold_epoch >= 0),
    CONSTRAINT chk_write_hold_permits_state
        CHECK (state IN ('in_flight', 'uncertain', 'quiesced')),
    CONSTRAINT chk_write_hold_permits_quiesced
        CHECK (
            (state = 'quiesced' AND quiesced_at IS NOT NULL AND quiesced_at >= acquired_at)
            OR (state IN ('in_flight', 'uncertain') AND quiesced_at IS NULL)
        ),
    CONSTRAINT chk_write_hold_permits_window
        CHECK (deadline_at > acquired_at AND deadline_at <= acquired_at + INTERVAL '30 seconds')
);

CREATE INDEX idx_write_hold_permits_datasource
    ON public.write_hold_permits (datasource_id, acquired_at, permit_id);

-- Every decision admitted before this migration becomes recoverable work, due at its deadline.
INSERT INTO public.write_recovery_work (decision_id, datasource_id, next_attempt_at, attempts)
SELECT decision_id, datasource_id, deadline_at, 0
  FROM public.write_admissions
 WHERE state = 'admitted'
ON CONFLICT (decision_id) DO NOTHING;

-- Explicit least-privilege DML grants for the runtime login (#1236, V70). Append-only and guarded
-- updates are enforced by WriteTransitionSqlAppendOnlyTest, as V72's are by WriteAdmissionSqlAppendOnlyTest.
REVOKE ALL ON TABLE
    public.write_transitions,
    public.write_transition_fences,
    public.write_transition_decisions,
    public.write_recovery_work,
    public.write_restore_holds,
    public.write_hold_permits
FROM PUBLIC, "${runtimeRole}";

GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
    public.write_transitions,
    public.write_transition_fences,
    public.write_transition_decisions,
    public.write_recovery_work,
    public.write_restore_holds,
    public.write_hold_permits
TO "${runtimeRole}";
