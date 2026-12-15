-- =============================================================================
-- Datapipelines Write Settlement Contract v1 — PostgreSQL Writer Installation
--
-- Pure SQL (no psql commands). Installed once in a single transaction by the
-- separate writer migration owner role (never a superuser, never the runtime
-- login). Pre-create NOLOGIN group role `dp_settlement_runtime` and grant it
-- only to the dedicated writer runtime login before running this script.
--
-- Operator invocation:
--   psql -X -v ON_ERROR_STOP=1 -f install.sql
--   psql -X -v ON_ERROR_STOP=1 -f verify.sql
-- =============================================================================

BEGIN;

SET LOCAL search_path = pg_catalog;

DO $precheck$
DECLARE
    v_role RECORD;
BEGIN
    SELECT rolname, rolcanlogin, rolsuper, rolcreatedb, rolcreaterole, rolbypassrls, rolreplication
      INTO v_role
      FROM pg_catalog.pg_roles
     WHERE rolname = 'dp_settlement_runtime';

    IF NOT FOUND THEN
        RAISE EXCEPTION 'dp_settlement: NOLOGIN group role dp_settlement_runtime must exist before installation';
    END IF;

    IF v_role.rolcanlogin THEN
        RAISE EXCEPTION 'dp_settlement: dp_settlement_runtime must be NOLOGIN';
    END IF;

    IF v_role.rolsuper OR v_role.rolcreatedb OR v_role.rolcreaterole OR v_role.rolbypassrls OR v_role.rolreplication THEN
        RAISE EXCEPTION 'dp_settlement: dp_settlement_runtime must not carry elevated attributes';
    END IF;

    IF current_user = 'dp_settlement_runtime' THEN
        RAISE EXCEPTION 'dp_settlement: installation must run as the separate migration owner';
    END IF;
END
$precheck$;

CREATE SCHEMA IF NOT EXISTS dp_settlement;

CREATE TABLE dp_settlement.contract (
    writer_contract_version INTEGER     PRIMARY KEY,
    installed_at            TIMESTAMPTZ NOT NULL DEFAULT pg_catalog.now(),
    CONSTRAINT chk_dp_settlement_contract_version CHECK (writer_contract_version = 1)
);

INSERT INTO dp_settlement.contract (writer_contract_version) VALUES (1);

CREATE TABLE dp_settlement.receipts (
    decision_id    UUID        PRIMARY KEY,
    command_digest BYTEA       NOT NULL,
    outcome        TEXT        NOT NULL,
    receipt_ref    UUID        NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT pg_catalog.now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT pg_catalog.now(),
    CONSTRAINT chk_dp_settlement_receipts_digest_len CHECK (pg_catalog.octet_length(command_digest) = 32),
    CONSTRAINT chk_dp_settlement_receipts_outcome CHECK (outcome IN ('claimed', 'committed', 'refused', 'cancelled')),
    CONSTRAINT chk_dp_settlement_receipts_ref CHECK (
        (outcome IN ('committed', 'refused') AND receipt_ref IS NOT NULL)
        OR (outcome IN ('claimed', 'cancelled') AND receipt_ref IS NULL)
    )
);

CREATE FUNCTION dp_settlement.enforce_contract_immutability()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = pg_catalog
AS $fn_contract$
BEGIN
    RAISE EXCEPTION 'dp_settlement: contract version row is immutable'
        USING ERRCODE = 'restrict_violation';
END;
$fn_contract$;

CREATE TRIGGER trg_dp_settlement_contract_immutable
    BEFORE INSERT OR UPDATE OR DELETE ON dp_settlement.contract
    FOR EACH ROW
    EXECUTE FUNCTION dp_settlement.enforce_contract_immutability();

CREATE FUNCTION dp_settlement.forbid_committed_claimed()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog
AS $fn_claimed$
DECLARE
    v_outcome TEXT;
BEGIN
    SELECT r.outcome
      INTO v_outcome
      FROM dp_settlement.receipts r
     WHERE r.decision_id = NEW.decision_id;

    IF v_outcome = 'claimed' THEN
        RAISE EXCEPTION 'dp_settlement: decision % cannot commit in claimed state', NEW.decision_id
            USING ERRCODE = 'check_violation';
    END IF;

    RETURN NULL;
END;
$fn_claimed$;

CREATE CONSTRAINT TRIGGER trg_dp_settlement_forbid_committed_claimed
    AFTER INSERT OR UPDATE ON dp_settlement.receipts
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION dp_settlement.forbid_committed_claimed();

CREATE FUNCTION dp_settlement.enforce_immutability()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = pg_catalog
AS $fn_immutable$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'dp_settlement: receipts cannot be deleted'
            USING ERRCODE = 'restrict_violation';
    END IF;

    IF OLD.outcome <> 'claimed' THEN
        RAISE EXCEPTION 'dp_settlement: terminal receipt % is immutable', OLD.decision_id
            USING ERRCODE = 'restrict_violation';
    END IF;

    IF NEW.decision_id <> OLD.decision_id
        OR NEW.command_digest <> OLD.command_digest
        OR NEW.created_at <> OLD.created_at THEN
        RAISE EXCEPTION 'dp_settlement: immutable receipt columns cannot change'
            USING ERRCODE = 'restrict_violation';
    END IF;

    IF NEW.outcome NOT IN ('committed', 'refused') OR NEW.receipt_ref IS NULL THEN
        RAISE EXCEPTION 'dp_settlement: claimed receipt may only finish as committed or refused with receipt_ref'
            USING ERRCODE = 'check_violation';
    END IF;

    RETURN NEW;
END;
$fn_immutable$;

CREATE TRIGGER trg_dp_settlement_enforce_immutability
    BEFORE UPDATE OR DELETE ON dp_settlement.receipts
    FOR EACH ROW
    EXECUTE FUNCTION dp_settlement.enforce_immutability();

CREATE FUNCTION dp_settlement.claim(p_decision_id UUID, p_command_digest BYTEA)
RETURNS TABLE(status TEXT, outcome TEXT, receipt_ref UUID)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog
AS $fn_claim$
DECLARE
    v_digest      BYTEA;
    v_outcome     TEXT;
    v_receipt_ref UUID;
BEGIN
    IF p_decision_id IS NULL OR p_command_digest IS NULL OR pg_catalog.octet_length(p_command_digest) <> 32 THEN
        RAISE EXCEPTION 'dp_settlement: claim requires non-null decision_id and 32-byte command_digest'
            USING ERRCODE = 'invalid_parameter_value';
    END IF;

    INSERT INTO dp_settlement.receipts (decision_id, command_digest, outcome, receipt_ref)
    VALUES (p_decision_id, p_command_digest, 'claimed', NULL)
    ON CONFLICT (decision_id) DO NOTHING;

    IF FOUND THEN
        RETURN QUERY SELECT 'claimed'::TEXT, 'claimed'::TEXT, NULL::UUID;
        RETURN;
    END IF;

    SELECT r.command_digest, r.outcome, r.receipt_ref
      INTO v_digest, v_outcome, v_receipt_ref
      FROM dp_settlement.receipts r
     WHERE r.decision_id = p_decision_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'dp_settlement: conflicting receipt % vanished after conflict', p_decision_id
            USING ERRCODE = 'serialization_failure';
    END IF;

    IF v_digest <> p_command_digest THEN
        RETURN QUERY SELECT 'digest_mismatch'::TEXT, v_outcome, NULL::UUID;
        RETURN;
    END IF;

    IF v_outcome = 'claimed' THEN
        RETURN QUERY SELECT 'already_claimed'::TEXT, 'claimed'::TEXT, NULL::UUID;
        RETURN;
    END IF;

    RETURN QUERY SELECT 'existing'::TEXT, v_outcome, v_receipt_ref;
END;
$fn_claim$;

CREATE FUNCTION dp_settlement.finish(p_decision_id UUID, p_command_digest BYTEA, p_outcome TEXT, p_receipt_ref UUID)
RETURNS TABLE(outcome TEXT, receipt_ref UUID)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog
AS $fn_finish$
BEGIN
    IF p_decision_id IS NULL
        OR p_command_digest IS NULL
        OR pg_catalog.octet_length(p_command_digest) <> 32
        OR p_outcome NOT IN ('committed', 'refused')
        OR p_receipt_ref IS NULL THEN
        RAISE EXCEPTION 'dp_settlement: finish requires valid decision_id, 32-byte digest, committed/refused outcome, and receipt_ref'
            USING ERRCODE = 'invalid_parameter_value';
    END IF;

    UPDATE dp_settlement.receipts r
       SET outcome = p_outcome,
           receipt_ref = p_receipt_ref,
           updated_at = pg_catalog.now()
     WHERE r.decision_id = p_decision_id
       AND r.command_digest = p_command_digest
       AND r.outcome = 'claimed';

    IF NOT FOUND THEN
        RAISE EXCEPTION 'dp_settlement: no active matching claim for decision %', p_decision_id
            USING ERRCODE = 'no_data_found';
    END IF;

    RETURN QUERY SELECT p_outcome, p_receipt_ref;
END;
$fn_finish$;

CREATE FUNCTION dp_settlement.cancel(p_decision_id UUID, p_command_digest BYTEA)
RETURNS TABLE(status TEXT, outcome TEXT, receipt_ref UUID)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog
AS $fn_cancel$
DECLARE
    v_digest      BYTEA;
    v_outcome     TEXT;
    v_receipt_ref UUID;
BEGIN
    IF p_decision_id IS NULL OR p_command_digest IS NULL OR pg_catalog.octet_length(p_command_digest) <> 32 THEN
        RAISE EXCEPTION 'dp_settlement: cancel requires non-null decision_id and 32-byte command_digest'
            USING ERRCODE = 'invalid_parameter_value';
    END IF;

    INSERT INTO dp_settlement.receipts (decision_id, command_digest, outcome, receipt_ref)
    VALUES (p_decision_id, p_command_digest, 'cancelled', NULL)
    ON CONFLICT (decision_id) DO NOTHING;

    IF FOUND THEN
        RETURN QUERY SELECT 'cancelled'::TEXT, 'cancelled'::TEXT, NULL::UUID;
        RETURN;
    END IF;

    SELECT r.command_digest, r.outcome, r.receipt_ref
      INTO v_digest, v_outcome, v_receipt_ref
      FROM dp_settlement.receipts r
     WHERE r.decision_id = p_decision_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'dp_settlement: conflicting receipt % vanished after cancel conflict', p_decision_id
            USING ERRCODE = 'serialization_failure';
    END IF;

    IF v_digest <> p_command_digest THEN
        RETURN QUERY SELECT 'digest_mismatch'::TEXT, v_outcome, NULL::UUID;
        RETURN;
    END IF;

    IF v_outcome = 'claimed' THEN
        RAISE EXCEPTION 'dp_settlement: cannot cancel active claim % in the same transaction', p_decision_id
            USING ERRCODE = 'check_violation';
    END IF;

    RETURN QUERY SELECT 'existing'::TEXT, v_outcome, v_receipt_ref;
END;
$fn_cancel$;

CREATE FUNCTION dp_settlement.lookup(p_decision_id UUID, p_command_digest BYTEA)
RETURNS TABLE(status TEXT, outcome TEXT, receipt_ref UUID)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog
AS $fn_lookup$
DECLARE
    v_digest      BYTEA;
    v_outcome     TEXT;
    v_receipt_ref UUID;
BEGIN
    IF p_decision_id IS NULL OR p_command_digest IS NULL OR pg_catalog.octet_length(p_command_digest) <> 32 THEN
        RAISE EXCEPTION 'dp_settlement: lookup requires non-null decision_id and 32-byte command_digest'
            USING ERRCODE = 'invalid_parameter_value';
    END IF;

    SELECT r.command_digest, r.outcome, r.receipt_ref
      INTO v_digest, v_outcome, v_receipt_ref
      FROM dp_settlement.receipts r
     WHERE r.decision_id = p_decision_id;

    IF NOT FOUND OR v_outcome = 'claimed' THEN
        RETURN QUERY SELECT 'not_found'::TEXT, NULL::TEXT, NULL::UUID;
        RETURN;
    END IF;

    IF v_digest <> p_command_digest THEN
        RETURN QUERY SELECT 'digest_mismatch'::TEXT, v_outcome, NULL::UUID;
        RETURN;
    END IF;

    RETURN QUERY SELECT 'found'::TEXT, v_outcome, v_receipt_ref;
END;
$fn_lookup$;

REVOKE ALL ON SCHEMA dp_settlement FROM PUBLIC, dp_settlement_runtime;
REVOKE ALL ON TABLE dp_settlement.contract, dp_settlement.receipts FROM PUBLIC, dp_settlement_runtime;
REVOKE ALL ON FUNCTION
    dp_settlement.claim(UUID, BYTEA),
    dp_settlement.finish(UUID, BYTEA, TEXT, UUID),
    dp_settlement.cancel(UUID, BYTEA),
    dp_settlement.lookup(UUID, BYTEA),
    dp_settlement.forbid_committed_claimed(),
    dp_settlement.enforce_immutability(),
    dp_settlement.enforce_contract_immutability()
FROM PUBLIC, dp_settlement_runtime;

ALTER DEFAULT PRIVILEGES IN SCHEMA dp_settlement REVOKE ALL ON TABLES FROM PUBLIC, dp_settlement_runtime;
ALTER DEFAULT PRIVILEGES IN SCHEMA dp_settlement REVOKE ALL ON SEQUENCES FROM PUBLIC, dp_settlement_runtime;
ALTER DEFAULT PRIVILEGES IN SCHEMA dp_settlement REVOKE ALL ON FUNCTIONS FROM PUBLIC, dp_settlement_runtime;

GRANT USAGE ON SCHEMA dp_settlement TO dp_settlement_runtime;
GRANT SELECT ON TABLE dp_settlement.contract TO dp_settlement_runtime;
GRANT EXECUTE ON FUNCTION dp_settlement.claim(UUID, BYTEA) TO dp_settlement_runtime;
GRANT EXECUTE ON FUNCTION dp_settlement.finish(UUID, BYTEA, TEXT, UUID) TO dp_settlement_runtime;
GRANT EXECUTE ON FUNCTION dp_settlement.cancel(UUID, BYTEA) TO dp_settlement_runtime;
GRANT EXECUTE ON FUNCTION dp_settlement.lookup(UUID, BYTEA) TO dp_settlement_runtime;

COMMIT;
