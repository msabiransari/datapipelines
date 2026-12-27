-- v1. Execute as the independent deployment owner, once, against a virgin dedicated database.
-- Supply quoted identifiers for witnessSchema, witnessOperator and witnessRuntime at installation.
-- Installation and target UUIDs are public pins. A migration of either participant never runs this script.
BEGIN;

DO $check$
BEGIN
    IF pg_is_in_recovery() OR current_setting('synchronous_commit') <> 'on'
        OR current_setting('fsync') <> 'on' OR current_setting('full_page_writes') <> 'on' THEN
        RAISE EXCEPTION 'witness primary is not durable';
    END IF;
END
$check$;

CREATE SCHEMA "${witnessSchema}";
REVOKE ALL ON SCHEMA "${witnessSchema}" FROM PUBLIC;
SET LOCAL search_path = pg_catalog, "${witnessSchema}", pg_temp;

CREATE TABLE "${witnessSchema}".authority (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    protocol INTEGER NOT NULL CHECK (protocol = 1),
    installation UUID NOT NULL UNIQUE,
    witness UUID NOT NULL UNIQUE,
    primary_id TEXT NOT NULL
);
INSERT INTO "${witnessSchema}".authority(protocol, installation, witness, primary_id)
SELECT 1, '${installation}'::uuid, '${witness}'::uuid, system_identifier::text
FROM pg_control_system();

-- History and its selector have no runtime DML privileges. The frame carries both IDs,
-- the exact predecessor digest and the complete transition evidence in network byte order.
CREATE TABLE "${witnessSchema}".journal (
    installation UUID NOT NULL REFERENCES "${witnessSchema}".authority(installation),
    sequence BIGINT NOT NULL CHECK (sequence >= 0),
    fence BIGINT NOT NULL CHECK (fence >= 0),
    predecessor BYTEA,
    kind SMALLINT NOT NULL CHECK (kind BETWEEN 1 AND 7),
    frame BYTEA NOT NULL CHECK (octet_length(frame) BETWEEN 87 AND 1048576),
    digest BYTEA GENERATED ALWAYS AS (sha256(frame)) STORED,
    PRIMARY KEY (installation, sequence),
    UNIQUE (installation, digest),
    FOREIGN KEY (installation, predecessor) REFERENCES "${witnessSchema}".journal(installation, digest),
    CHECK ((sequence = 0) = (predecessor IS NULL) AND (sequence = 0) = (kind = 1))
);

CREATE TABLE "${witnessSchema}".head (
    installation UUID PRIMARY KEY,
    digest BYTEA NOT NULL,
    FOREIGN KEY (installation, digest) REFERENCES "${witnessSchema}".journal(installation, digest)
);

CREATE FUNCTION "${witnessSchema}".pinned_primary() RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path FROM CURRENT AS $check$
    SELECT NOT pg_is_in_recovery() AND EXISTS (
        SELECT FROM authority a, pg_control_system() p WHERE a.primary_id = p.system_identifier::text
    )
$check$;

CREATE VIEW "${witnessSchema}".committed WITH (security_barrier = true) AS
SELECT a.protocol, a.installation, a.witness, a.primary_id, j.sequence, j.fence,
       j.kind, j.digest, j.frame
  FROM "${witnessSchema}".authority a
  JOIN "${witnessSchema}".head h USING (installation)
  JOIN "${witnessSchema}".journal j ON j.installation = h.installation AND j.digest = h.digest
 WHERE "${witnessSchema}".pinned_primary();

-- The read-only replay cursor is bounded by the selected head, never by the largest append.
CREATE VIEW "${witnessSchema}".committed_prefix WITH (security_barrier = true) AS
SELECT c.protocol, c.installation, c.witness, c.primary_id, j.sequence, j.fence,
       j.kind, j.digest, j.frame, c.digest AS committed_digest
  FROM "${witnessSchema}".committed c
  JOIN "${witnessSchema}".journal j ON j.installation = c.installation AND j.sequence <= c.sequence;

-- The ungranted routine constructs the frame itself. No caller supplies a digest, sequence,
-- record location or enrollment bit. The update and the journal append share the caller's xact.
CREATE FUNCTION "${witnessSchema}".append_checked(
    deployment uuid, backend uuid, expected bytea, prior_fence bigint, next_fence bigint, transition integer, evidence bytea
) RETURNS bytea LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $body$
DECLARE
    prior record;
    next_sequence bigint;
    encoded bytea;
    next_digest bytea;
BEGIN
    IF pg_is_in_recovery() OR current_setting('synchronous_commit') <> 'on'
       OR current_setting('fsync') <> 'on' OR current_setting('full_page_writes') <> 'on'
       OR NOT pinned_primary()
       OR NOT EXISTS (SELECT FROM authority WHERE installation = deployment AND witness = backend AND protocol = 1)
       OR next_fence IS NULL OR next_fence < 0 OR evidence IS NULL OR octet_length(evidence) NOT BETWEEN 1 AND 1048490
       OR transition IS NULL OR transition NOT BETWEEN 1 AND 7 THEN
        RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
    END IF;
    IF transition = 1 THEN
        LOCK TABLE head IN ACCESS EXCLUSIVE MODE;
        IF expected IS NOT NULL OR prior_fence IS NOT NULL OR EXISTS (SELECT FROM journal) OR EXISTS (SELECT FROM head) THEN
            RAISE EXCEPTION 'not virgin' USING ERRCODE = '55000';
        END IF;
        next_sequence := 0;
    ELSE
        -- Acquire the selector before joining its entry. If a peer wins during the wait,
        -- a join in the locking statement can retain the loser's pre-wait snapshot.
        PERFORM FROM head WHERE installation = deployment FOR UPDATE;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'unavailable' USING ERRCODE = '55000';
        END IF;
        SELECT j.sequence, j.fence, j.digest, j.kind INTO STRICT prior
          FROM head h JOIN journal j USING (installation, digest)
         WHERE h.installation = deployment;
        IF prior.digest IS DISTINCT FROM expected OR prior.fence IS DISTINCT FROM prior_fence OR next_fence < prior.fence
           OR prior.kind = 6 OR (transition IN (2,3,4) AND next_fence <> prior.fence) THEN
            RAISE EXCEPTION 'stale predecessor' USING ERRCODE = '55000';
        END IF;
        next_sequence := prior.sequence + 1;
    END IF;
    encoded := decode('01', 'hex') || uuid_send(deployment) || uuid_send(backend)
        || int8send(next_sequence) || int8send(next_fence) || coalesce(expected, decode(repeat('00', 32), 'hex'))
        || set_byte(decode('00','hex'), 0, transition) || int4send(octet_length(evidence)) || evidence;
    INSERT INTO journal(installation, sequence, fence, predecessor, kind, frame)
    VALUES (deployment, next_sequence, next_fence, expected, transition, encoded)
    RETURNING digest INTO next_digest;
    IF transition = 1 THEN
        INSERT INTO head(installation, digest) VALUES (deployment, next_digest);
    ELSE
        UPDATE head SET digest = next_digest WHERE installation = deployment AND digest = expected;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'head changed' USING ERRCODE = '55000';
        END IF;
    END IF;
    RETURN next_digest;
END
$body$;

CREATE FUNCTION "${witnessSchema}".normal_transition(
    deployment uuid, backend uuid, expected bytea, epoch bigint, transition integer, evidence bytea
) RETURNS bytea LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $body$
BEGIN
    IF transition IS NULL OR transition NOT IN (2,3,4) THEN
        RAISE EXCEPTION 'custody required' USING ERRCODE = '42501';
    END IF;
    RETURN append_checked(deployment, backend, expected, epoch, epoch, transition, evidence);
END
$body$;

CREATE FUNCTION "${witnessSchema}".custody_transition(
    deployment uuid, backend uuid, expected bytea, prior_fence bigint, next_fence bigint, transition integer, evidence bytea
) RETURNS bytea LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $body$
BEGIN
    IF transition IS NULL OR transition NOT IN (1,2,5,6,7) THEN
        RAISE EXCEPTION 'invalid custody transition' USING ERRCODE = '42501';
    END IF;
    RETURN append_checked(deployment, backend, expected, prior_fence, next_fence, transition, evidence);
END
$body$;

REVOKE ALL ON ALL TABLES IN SCHEMA "${witnessSchema}" FROM PUBLIC, "${witnessRuntime}", "${witnessOperator}";
REVOKE ALL ON ALL ROUTINES IN SCHEMA "${witnessSchema}" FROM PUBLIC, "${witnessRuntime}", "${witnessOperator}";
REVOKE CREATE ON SCHEMA public FROM PUBLIC, "${witnessRuntime}", "${witnessOperator}";
GRANT USAGE ON SCHEMA "${witnessSchema}" TO "${witnessRuntime}", "${witnessOperator}";
GRANT SELECT ON "${witnessSchema}".committed, "${witnessSchema}".committed_prefix TO "${witnessRuntime}", "${witnessOperator}";
-- PostgreSQL evaluates predicates in the calling role even on a security-barrier view.
GRANT EXECUTE ON FUNCTION "${witnessSchema}".pinned_primary() TO "${witnessRuntime}", "${witnessOperator}";
GRANT EXECUTE ON FUNCTION "${witnessSchema}".normal_transition(uuid,uuid,bytea,bigint,integer,bytea) TO "${witnessRuntime}";
GRANT EXECUTE ON FUNCTION "${witnessSchema}".custody_transition(uuid,uuid,bytea,bigint,bigint,integer,bytea) TO "${witnessOperator}";
COMMIT;
