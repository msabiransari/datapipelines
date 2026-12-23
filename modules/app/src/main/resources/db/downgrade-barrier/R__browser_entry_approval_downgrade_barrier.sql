-- =============================================================================
-- DOWNGRADE BARRIER for V79 (#1338, implementation §2.4, metadata-db.md §7.7)
--
-- A binary that predates V79 resolves interactive Business clients without an
-- approved System origin and return: left to start on upgraded metadata it would
-- admit a browser or native client whose entry was never approved, or was
-- withdrawn. A shipped jar cannot be changed, so this repeatable migration is
-- the refusal.
--
-- HOW: this is a REPEATABLE migration in db/downgrade-barrier, following
-- R__shared_login_directory_downgrade_barrier.sql. A Flyway that has applied it
-- but does not resolve it (every binary built before V79, including the #1337
-- release) fails validation with "Detected applied migration not resolved
-- locally" and refuses to start.
--
-- ROLLBACK is a deliberate offline operator procedure (docs/metadata-db.md
-- "Rolling back V79"): drain and exclude all writers, restore from a compatible
-- pre-V79 checkpoint — never delete this marker to reopen an unguarded writer
-- on live upgraded data.
-- =============================================================================

COMMENT ON TABLE public.auth_entry_approvals IS
    'Approved exact browser origins and returns (#1338, V79). A binary built before V79 must not run on this schema: see the downgrade barrier migration and docs/metadata-db.md "Rolling back V79".';
