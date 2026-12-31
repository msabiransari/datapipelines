-- =============================================================================
-- DOWNGRADE BARRIER for V78 (#1337, implementation §2.2, metadata-db.md §7.7)
--
-- A binary that predates V78 writes directly to public.users and
-- business_auth.identity_links without consulting public.auth_identities,
-- public.auth_identity_bindings or public.auth_directory_readiness: left to
-- start on upgraded metadata it would bypass the shared login directory or
-- crash with constraint errors while holding live traffic. A shipped jar
-- cannot be changed, so this repeatable migration is the refusal.
--
-- HOW: this is a REPEATABLE migration in db/downgrade-barrier, following
-- R__published_endpoint_method_downgrade_barrier.sql. A Flyway that has
-- applied it but does not resolve it (every binary built before V78) fails
-- validation with "Detected applied migration not resolved locally" and refuses
-- to start.
--
-- ROLLBACK is a deliberate offline operator procedure (docs/metadata-db.md
-- "Rolling back V78"): drain and exclude all writers, restore from a compatible
-- pre-V78 checkpoint — never delete this marker to reopen an unguarded writer
-- on live upgraded data.
-- =============================================================================

COMMENT ON TABLE public.auth_identities IS
    'Shared human login directory (#1337, V78). A binary built before V78 must not run on this schema: see the downgrade barrier migration and docs/metadata-db.md "Rolling back V78".';
