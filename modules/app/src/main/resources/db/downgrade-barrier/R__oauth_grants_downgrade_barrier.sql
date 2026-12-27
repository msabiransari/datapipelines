-- =============================================================================
-- DOWNGRADE BARRIER for V81 (#1239, dp-auth-phase-2 A02a, metadata-db.md §7.22)
--
-- A binary that predates V81 cannot read an `oauth_internal` transition row: its
-- recovery sweep would refuse or misread a closure that is still settling, and
-- its session guards do not know the protocol states Business V7 adds. Left to
-- start on upgraded metadata it could leave a revoked grant's writes unsettled.
-- A shipped jar cannot be changed, so this repeatable migration is the refusal.
--
-- HOW: a REPEATABLE migration in db/downgrade-barrier, following
-- R__browser_entry_approval_downgrade_barrier.sql. A Flyway that has applied it
-- but does not resolve it (every binary built before V81) fails validation with
-- "Detected applied migration not resolved locally" and refuses to start. The
-- check protects new starts only: stop every older process first.
--
-- ROLLBACK is a deliberate offline operator procedure (docs/metadata-db.md
-- "Rolling back V81"): keep traffic closed, settle the admitted writes, restore
-- a compatible pre-V81 checkpoint. Never delete this marker to reopen an older
-- writer on live upgraded data.
-- =============================================================================

COMMENT ON TABLE public.oauth_revocations IS
    'Durable OAuth closure receipts (#1239, V81). A binary built before V81 must not run on this schema: see the downgrade barrier migration and docs/metadata-db.md "Rolling back V81".';
