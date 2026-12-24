-- Old Business writers must be drained before this migration starts.
LOCK TABLE business_auth.assignments IN ACCESS EXCLUSIVE MODE;
CREATE EXTENSION IF NOT EXISTS btree_gist WITH SCHEMA business_auth;
SET LOCAL search_path = pg_catalog, business_auth;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_extension e JOIN pg_namespace n ON n.oid = e.extnamespace
        WHERE e.extname = 'btree_gist' AND n.nspname = 'business_auth'
    ) OR (
        SELECT count(*)
          FROM pg_opclass c JOIN pg_namespace n ON n.oid = c.opcnamespace
          JOIN pg_am am ON am.oid = c.opcmethod
         WHERE am.amname = 'gist'
           AND (
               (n.nspname = 'business_auth' AND c.opcname IN ('gist_uuid_ops', 'gist_int4_ops') AND EXISTS (
                   SELECT 1 FROM pg_depend d JOIN pg_extension e ON d.refobjid = e.oid
                   WHERE d.classid = 'pg_opclass'::regclass AND d.objid = c.oid AND d.deptype = 'e'
                     AND d.refclassid = 'pg_extension'::regclass AND e.extname = 'btree_gist'
               )) OR (n.nspname = 'pg_catalog' AND c.opcname = 'range_ops')
           )
    ) <> 3 THEN
        RAISE EXCEPTION 'Business V5 requires btree_gist in business_auth with UUID, integer and range GiST operator classes';
    END IF;
END
$$;

ALTER TABLE business_auth.assignments ADD COLUMN principal_kind TEXT;
UPDATE business_auth.assignments a
   SET principal_kind = p.kind
  FROM business_auth.principals p
 WHERE p.id = a.principal_id;

ALTER TABLE business_auth.assignments
    ALTER COLUMN principal_kind SET NOT NULL,
    ADD CONSTRAINT chk_business_assignments_principal_kind CHECK (principal_kind IN ('human', 'service')),
    ADD CONSTRAINT fk_business_assignments_principal_kind FOREIGN KEY (principal_id, principal_kind)
        REFERENCES business_auth.principals (id, kind) ON DELETE RESTRICT,
    ADD COLUMN hold_assignment_id UUID,
    ADD COLUMN hold_phase TEXT GENERATED ALWAYS AS (CASE WHEN status = 'ACTIVE' THEN 'active' ELSE 'ended' END) STORED,
    ADD COLUMN hold_reduction_request_id UUID,
    ADD COLUMN hold_reduction_transition_id UUID;

ALTER TABLE business_auth.command_receipts
    ADD COLUMN hold_release_audit_id UUID CONSTRAINT fk_business_receipts_hold_release_audit
    REFERENCES business_auth.audit_events (id) ON DELETE RESTRICT;

CREATE TABLE business_auth.assignment_hold_members (
    assignment_id UUID NOT NULL,
    principal_id UUID NOT NULL,
    tenant_id UUID NOT NULL,
    phase TEXT NOT NULL,
    CONSTRAINT pk_business_assignment_hold_members PRIMARY KEY (assignment_id, principal_id, tenant_id, phase),
    CONSTRAINT chk_business_assignment_hold_phase CHECK (phase IN ('active', 'ended'))
);

WITH disputed AS (
    SELECT DISTINCT a.principal_id, a.tenant_id
      FROM business_auth.assignments a
      JOIN business_auth.assignments b
        ON b.principal_id = a.principal_id AND b.tenant_id = a.tenant_id AND b.id > a.id
       AND b.principal_kind = 'human' AND b.scope = 'tenant' AND b.status = 'ACTIVE'
       AND tstzrange(b.valid_from, b.valid_until, '[)') && tstzrange(a.valid_from, a.valid_until, '[)')
     WHERE a.principal_kind = 'human' AND a.scope = 'tenant' AND a.status = 'ACTIVE'
)
INSERT INTO business_auth.assignment_hold_members (assignment_id, principal_id, tenant_id, phase)
SELECT a.id, a.principal_id, a.tenant_id, phases.phase
  FROM business_auth.assignments a
  JOIN disputed d ON d.principal_id = a.principal_id AND d.tenant_id = a.tenant_id
 CROSS JOIN (VALUES ('active'), ('ended')) phases (phase)
 WHERE a.principal_kind = 'human' AND a.scope = 'tenant' AND a.status = 'ACTIVE';

UPDATE business_auth.assignments a
   SET hold_assignment_id = a.id
 WHERE EXISTS (
    SELECT 1 FROM business_auth.assignment_hold_members h
     WHERE h.assignment_id = a.id AND h.phase = 'active'
 );

ALTER TABLE business_auth.assignments
    ADD CONSTRAINT chk_business_assignments_hold_marker CHECK (
        hold_assignment_id IS NULL OR (hold_assignment_id = id AND principal_kind = 'human' AND scope = 'tenant')
    ),
    ADD CONSTRAINT chk_business_assignments_hold_reduction CHECK (
        (hold_reduction_request_id IS NULL AND hold_reduction_transition_id IS NULL) OR
        (hold_assignment_id IS NOT NULL AND hold_reduction_request_id IS NOT NULL AND hold_reduction_transition_id IS NOT NULL)
    ),
    ADD CONSTRAINT fk_business_assignments_hold_member FOREIGN KEY (hold_assignment_id, principal_id, tenant_id, hold_phase)
        REFERENCES business_auth.assignment_hold_members (assignment_id, principal_id, tenant_id, phase) ON DELETE RESTRICT,
    ADD CONSTRAINT ex_business_assignments_tenant_interval EXCLUDE USING gist (
        principal_id business_auth.gist_uuid_ops WITH OPERATOR(pg_catalog.=),
        tenant_id business_auth.gist_uuid_ops WITH OPERATOR(pg_catalog.=),
        tstzrange(valid_from, valid_until, '[)') pg_catalog.range_ops WITH OPERATOR(pg_catalog.&&)
    ) WHERE (principal_kind = 'human' AND scope = 'tenant' AND status = 'ACTIVE' AND hold_assignment_id IS NULL),
    ADD CONSTRAINT ex_business_assignments_tenant_hold EXCLUDE USING gist (
        principal_id business_auth.gist_uuid_ops WITH OPERATOR(pg_catalog.=),
        tenant_id business_auth.gist_uuid_ops WITH OPERATOR(pg_catalog.=),
        (CASE WHEN hold_assignment_id IS NULL THEN 0 ELSE 1 END) business_auth.gist_int4_ops WITH OPERATOR(pg_catalog.<>)
    ) WHERE (principal_kind = 'human' AND scope = 'tenant' AND (status = 'ACTIVE' OR hold_assignment_id IS NOT NULL))
    DEFERRABLE INITIALLY IMMEDIATE;

CREATE INDEX idx_business_assignments_human_tenant ON business_auth.assignments (principal_id, tenant_id)
    WHERE principal_kind = 'human' AND scope = 'tenant';
CREATE INDEX idx_business_assignment_hold_members_pair ON business_auth.assignment_hold_members (principal_id, tenant_id);

REVOKE ALL ON business_auth.assignment_hold_members FROM PUBLIC, "${runtimeRole}";
GRANT SELECT, DELETE ON business_auth.assignment_hold_members TO "${runtimeRole}";
