-- Drain and exclude older Business writers before installing the new receipt bindings.
-- Keep the historical receipts and all V5 hold membership and settlement references.
LOCK TABLE business_auth.installation IN ACCESS EXCLUSIVE MODE;
LOCK TABLE business_auth.assignments IN ACCESS EXCLUSIVE MODE;
LOCK TABLE business_auth.command_receipts IN ACCESS EXCLUSIVE MODE;

-- Only this backfill sets backfilled. Every marker the V6 writer appends is ordered and later than all backfilled ones.
CREATE TABLE business_auth.assignment_restore_boundaries (
    installation_id UUID NOT NULL,
    receipt_id UUID NOT NULL REFERENCES business_auth.command_receipts (id),
    authorization_revision BIGINT CHECK (authorization_revision > 0),
    restore_epoch BIGINT CHECK (restore_epoch > 0),
    backfilled BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (installation_id, receipt_id),
    CHECK (backfilled OR (authorization_revision IS NOT NULL AND restore_epoch IS NOT NULL))
);
CREATE UNIQUE INDEX idx_business_assignment_restore_boundary_order
    ON business_auth.assignment_restore_boundaries (installation_id, authorization_revision DESC);

INSERT INTO business_auth.assignment_restore_boundaries (
    installation_id, receipt_id, authorization_revision, restore_epoch, backfilled
)
SELECT i.installation_id, r.id,
       CASE WHEN r.result_revision <= i.authorization_revision AND NOT EXISTS (
          SELECT 1 FROM business_auth.command_receipts other WHERE other.id <> r.id AND other.result_revision = r.result_revision
       ) THEN r.result_revision END,
       CASE WHEN r.result_ref ~ '^restore_quarantine:epoch=[1-9][0-9]{0,18}$' THEN
          CASE WHEN substring(r.result_ref FROM 26)::numeric <= i.restore_epoch THEN substring(r.result_ref FROM 26)::bigint END
       END,
       TRUE
  FROM business_auth.installation i CROSS JOIN business_auth.command_receipts r
 WHERE r.state = 'APPLIED' AND r.command_kind = 'installation.restore_quarantine';

CREATE TABLE business_auth.assignment_births (
    assignment_id UUID PRIMARY KEY REFERENCES business_auth.assignments (id),
    installation_id UUID NOT NULL,
    receipt_id UUID NOT NULL UNIQUE REFERENCES business_auth.command_receipts (id),
    authorization_revision BIGINT NOT NULL CHECK (authorization_revision > 0)
);

INSERT INTO business_auth.assignment_births (assignment_id, installation_id, receipt_id, authorization_revision)
SELECT b.assignment_id, i.installation_id, b.receipt_id, b.result_revision
  FROM business_auth.installation i CROSS JOIN (
    SELECT a.id AS assignment_id, r.id AS receipt_id, r.result_revision, count(*) OVER (PARTITION BY a.id) AS candidates
      FROM business_auth.assignments a
      JOIN business_auth.command_receipts r ON r.result_ref = 'assignment:' || a.id::text
     WHERE a.principal_kind = 'human' AND a.scope = 'tenant'
       AND r.command_kind = 'assignment.grant' AND r.state = 'APPLIED' AND r.transition_id IS NULL
       AND r.scope = a.scope AND r.tenant_id = a.tenant_id
  ) b
 WHERE b.candidates = 1 AND b.result_revision <= i.authorization_revision
   AND NOT EXISTS (SELECT 1 FROM business_auth.command_receipts r WHERE r.result_revision = b.result_revision AND r.id <> b.receipt_id);

CREATE TABLE business_auth.assignment_restore_observations (
    installation_id UUID NOT NULL,
    receipt_id UUID NOT NULL,
    assignment_id UUID NOT NULL REFERENCES business_auth.assignments (id),
    principal_id UUID NOT NULL,
    tenant_id UUID NOT NULL,
    previous_status TEXT NOT NULL CHECK (previous_status IN ('ACTIVE', 'DISABLED', 'REVOKED')),
    valid_from TIMESTAMPTZ NOT NULL,
    valid_until TIMESTAMPTZ,
    provenance TEXT NOT NULL,
    previous_source_revision BIGINT NOT NULL CHECK (previous_source_revision > 0),
    previous_grant_revision BIGINT NOT NULL CHECK (previous_grant_revision > 0),
    resulting_source_revision BIGINT NOT NULL CHECK (resulting_source_revision > 0),
    resulting_grant_revision BIGINT NOT NULL CHECK (resulting_grant_revision > 0),
    hold_assignment_id UUID,
    hold_reduction_request_id UUID,
    hold_reduction_transition_id UUID,
    PRIMARY KEY (installation_id, receipt_id, assignment_id),
    FOREIGN KEY (installation_id, receipt_id) REFERENCES business_auth.assignment_restore_boundaries (installation_id, receipt_id),
    CHECK (valid_until IS NULL OR valid_from < valid_until),
    CHECK (
        (previous_status = 'REVOKED' AND resulting_source_revision = previous_source_revision
            AND resulting_grant_revision = previous_grant_revision)
        OR (previous_status <> 'REVOKED' AND resulting_source_revision = previous_source_revision + 1
            AND resulting_grant_revision = previous_grant_revision + 1)
    )
);
CREATE INDEX idx_business_assignment_restore_observation_pair
    ON business_auth.assignment_restore_observations (installation_id, principal_id, tenant_id);

REVOKE ALL ON business_auth.assignment_restore_boundaries, business_auth.assignment_births,
    business_auth.assignment_restore_observations FROM PUBLIC, "${runtimeRole}";
GRANT SELECT, INSERT ON business_auth.assignment_restore_boundaries, business_auth.assignment_births,
    business_auth.assignment_restore_observations TO "${runtimeRole}";

CREATE TABLE business_auth.assignment_reduction_pins (
    receipt_id UUID PRIMARY KEY REFERENCES business_auth.command_receipts (id),
    assignment_id UUID NOT NULL REFERENCES business_auth.assignments (id),
    transition_id UUID NOT NULL UNIQUE,
    result_ref TEXT NOT NULL,
    source_revision BIGINT CHECK (source_revision > 0)
);

CREATE TABLE business_auth.assignment_restore_continuations (
    receipt_id UUID PRIMARY KEY REFERENCES business_auth.command_receipts (id),
    installation_id UUID NOT NULL,
    boundary_receipt_id UUID,
    assignment_id UUID NOT NULL REFERENCES business_auth.assignments (id),
    transition_id UUID NOT NULL UNIQUE,
    allocation_id UUID NOT NULL,
    recovery_epoch_id UUID NOT NULL,
    source_revision BIGINT NOT NULL CHECK (source_revision > 0),
    grant_revision BIGINT NOT NULL CHECK (grant_revision > 0),
    history_ref TEXT NOT NULL CHECK (btrim(history_ref) <> ''),
    FOREIGN KEY (installation_id, boundary_receipt_id) REFERENCES business_auth.assignment_restore_boundaries (installation_id, receipt_id)
);
CREATE INDEX idx_business_assignment_continuation_history
    ON business_auth.assignment_restore_continuations (installation_id, boundary_receipt_id, assignment_id, source_revision, grant_revision);

CREATE TABLE business_auth.assignment_restore_discharges (
    release_receipt_id UUID NOT NULL,
    assignment_id UUID NOT NULL,
    failed_transition_id UUID NOT NULL,
    completed_transition_id UUID NOT NULL,
    failed_receipt_id UUID NOT NULL REFERENCES business_auth.command_receipts (id),
    completed_receipt_id UUID NOT NULL REFERENCES business_auth.command_receipts (id),
    fence_key BYTEA NOT NULL CHECK (octet_length(fence_key) = 32),
    failed_epoch BIGINT NOT NULL CHECK (failed_epoch > 0),
    completed_epoch BIGINT NOT NULL CHECK (completed_epoch >= failed_epoch),
    allocation_id UUID NOT NULL,
    recovery_epoch_id UUID NOT NULL,
    restore_epoch BIGINT NOT NULL CHECK (restore_epoch > 0),
    boundary_receipt_id UUID,
    release_revision BIGINT NOT NULL CHECK (release_revision > 0),
    history_end TEXT NOT NULL CHECK (btrim(history_end) <> ''),
    original_pin TEXT NOT NULL,
    original_source_revision BIGINT NOT NULL CHECK (original_source_revision > 0),
    terminal_writes_json JSONB NOT NULL CHECK (jsonb_typeof(terminal_writes_json) = 'array'),
    PRIMARY KEY (release_receipt_id, assignment_id, failed_transition_id, completed_transition_id)
);

REVOKE ALL ON business_auth.assignment_reduction_pins, business_auth.assignment_restore_continuations,
    business_auth.assignment_restore_discharges FROM PUBLIC, "${runtimeRole}";
GRANT SELECT, INSERT ON business_auth.assignment_reduction_pins, business_auth.assignment_restore_continuations,
    business_auth.assignment_restore_discharges TO "${runtimeRole}";

CREATE TABLE business_auth.assignment_hold_recovery (
    episode_id UUID PRIMARY KEY,
    installation_id UUID NOT NULL,
    principal_id UUID NOT NULL,
    tenant_id UUID NOT NULL,
    restore_epoch BIGINT NOT NULL CHECK (restore_epoch > 0),
    boundary_receipt_id UUID,
    due_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    activation_revision BIGINT CHECK (activation_revision > 0),
    activation_receipt_id UUID,
    allocation_id UUID,
    recovery_epoch_id UUID,
    history_end TEXT,
    audit_id UUID UNIQUE REFERENCES business_auth.audit_events (id),
    CHECK (num_nonnulls(activation_revision, activation_receipt_id, allocation_id, recovery_epoch_id, history_end) IN (0, 5))
);
CREATE UNIQUE INDEX uq_business_assignment_hold_live_episode
    ON business_auth.assignment_hold_recovery (installation_id, principal_id, tenant_id) WHERE audit_id IS NULL;
CREATE INDEX idx_business_assignment_hold_recovery_due
    ON business_auth.assignment_hold_recovery (due_at, episode_id) WHERE audit_id IS NULL;

CREATE TABLE business_auth.assignment_hold_recovery_links (
    episode_id UUID NOT NULL REFERENCES business_auth.assignment_hold_recovery (episode_id),
    receipt_id UUID NOT NULL REFERENCES business_auth.command_receipts (id),
    PRIMARY KEY (episode_id, receipt_id)
);

INSERT INTO business_auth.assignment_hold_recovery (
    episode_id, installation_id, principal_id, tenant_id, restore_epoch, boundary_receipt_id
)
SELECT gen_random_uuid(), i.installation_id, pair.principal_id, pair.tenant_id, i.restore_epoch, marker.receipt_id
  FROM business_auth.installation i
 CROSS JOIN LATERAL (
    SELECT m.receipt_id, m.authorization_revision FROM business_auth.assignment_restore_boundaries m
     WHERE m.installation_id = i.installation_id ORDER BY m.authorization_revision DESC NULLS FIRST, m.receipt_id LIMIT 1
 ) marker
 CROSS JOIN LATERAL (
    SELECT DISTINCT a.principal_id, a.tenant_id FROM business_auth.assignments a
    LEFT JOIN business_auth.assignment_births b ON b.assignment_id = a.id AND b.installation_id = i.installation_id
    WHERE a.hold_assignment_id IS NOT NULL AND a.status <> 'ACTIVE'
      AND (b.assignment_id IS NULL OR marker.authorization_revision IS NULL OR b.authorization_revision <= marker.authorization_revision)
 ) pair;

REVOKE ALL ON business_auth.assignment_hold_recovery, business_auth.assignment_hold_recovery_links FROM PUBLIC, "${runtimeRole}";
GRANT SELECT, INSERT ON business_auth.assignment_hold_recovery, business_auth.assignment_hold_recovery_links TO "${runtimeRole}";
GRANT UPDATE (restore_epoch, boundary_receipt_id, due_at, attempts, activation_revision, activation_receipt_id,
    allocation_id, recovery_epoch_id, history_end, audit_id)
    ON business_auth.assignment_hold_recovery TO "${runtimeRole}";
