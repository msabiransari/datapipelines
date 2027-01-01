-- DP Pages source certifications (#1352, P6; provisional V85 before P9 renumbering).
-- Environment-local custodian certification register for exact (incarnation_id, generation) pairs of persistent
-- datasources read through Pages. Created empty; owned by the migration login; runtime login holds SELECT only.
--
-- Rollback procedure (metadata-db §7):
-- 1. Binary rollback alone leaves this additive table in place with Pages lease taking disabled; no schema edit needed.
-- 2. Schema rollback (keeping Flyway history consistent): stop all lease-taking processes, suppress restart, and
--    restore the matched pre-upgrade metadata database checkpoint together with its compatible pre-V85 binary.
--    Never edit flyway_schema_history or drop this table in place on a production database.
-- 3. Re-upgrading from that pre-upgrade checkpoint recreates this table empty; every persistent Pages source stays
--    refused until independently re-verified and freshly certified by the datasource custodian.
CREATE TABLE public.pages_source_certifications (
    incarnation_id UUID NOT NULL,
    generation BIGINT NOT NULL,
    certified_by TEXT NOT NULL DEFAULT session_user,
    certified_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    evidence_ref TEXT,
    PRIMARY KEY (incarnation_id, generation),
    CONSTRAINT chk_pages_source_certifications_evidence_ref_bytes
        CHECK (octet_length(convert_to(evidence_ref, 'UTF8')) <= 256)
);

REVOKE ALL PRIVILEGES ON TABLE public.pages_source_certifications FROM PUBLIC;
REVOKE INSERT, UPDATE, DELETE ON TABLE public.pages_source_certifications FROM "${runtimeRole}";
