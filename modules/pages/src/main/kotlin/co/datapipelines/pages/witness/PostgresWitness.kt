package co.datapipelines.pages.witness

import java.net.URI
import java.sql.Connection
import java.sql.ResultSet
import java.util.HexFormat
import javax.sql.DataSource

/** The deployment custodian verifies the server's independent storage identity before publishing these pins. */
class PrimaryWitnessPin(
    val identity: WitnessIdentity,
    val target: WitnessLocation.Postgres,
    val systemIdentifier: String,
    val login: String,
    val custodian: Boolean,
    participantPrimaries: Set<String>,
) {
    init {
        require(login.isNotBlank())
        require(participantPrimaries.isNotEmpty() && systemIdentifier !in participantPrimaries)
        require(participantPrimaries.all { it.toULongOrNull()?.toString() == it && it != "0" })
        require(systemIdentifier.toULongOrNull()?.toString() == systemIdentifier && systemIdentifier != "0")
    }
}

/** A dedicated datasource. Neither calling code nor the participant transaction lends a connection to the witness. */
class PostgresWitness(
    private val source: DataSource,
    private val pin: PrimaryWitnessPin,
) {
    private val schema = "\"" + pin.target.schema.replace("\"", "\"\"") + "\""

    /** The protected probe reads the selected journal entry and selector in one primary snapshot. */
    fun read(): WitnessEntry = checkNotNull(enrollmentHead())

    /** A zero-row view alone never establishes virginity. Enrollment additionally requires external custody proof. */
    fun enrollmentHead(): WitnessEntry? =
        transaction(readOnly = true) { db ->
            val sql =
                """
                SELECT protocol, installation, witness, primary_id, sequence, fence, kind, digest, frame,
                       octet_length(frame) AS length
                FROM $schema.committed
                WHERE installation = ? AND witness = ?
                """.trimIndent()
            db.prepareStatement(sql).use { query ->
                query.setObject(1, pin.identity.installation)
                query.setObject(2, pin.identity.witness)
                query.executeQuery().use { rows ->
                    if (!rows.next()) return@transaction null
                    val entry = verify(rows)
                    check(!rows.next())
                    entry
                }
            }
        }

    /** One primary statement streams only the selected prefix, ending at the enrollment frame. */
    fun replay(visit: (WitnessEntry) -> Unit): WitnessHead =
        transaction(readOnly = true) { db ->
            val sql =
                """
                SELECT protocol, installation, witness, primary_id, sequence, fence, kind, digest, frame,
                       octet_length(frame) AS length, committed_digest
                FROM $schema.committed_prefix
                WHERE installation = ? AND witness = ?
                ORDER BY sequence DESC
                """.trimIndent()
            db.prepareStatement(sql).use { query ->
                query.fetchSize = PREFIX_FETCH
                query.setObject(1, pin.identity.installation)
                query.setObject(2, pin.identity.witness)
                query.executeQuery().use { rows -> replayRows(rows, visit) }
            }
        }

    private fun replayRows(
        rows: ResultSet,
        visit: (WitnessEntry) -> Unit,
    ): WitnessHead {
        check(rows.next())
        var entry = verify(rows)
        val latest = entry.head
        check(latest.digest == HexFormat.of().formatHex(rows.getBytes("committed_digest")))
        visit(entry)
        while (rows.next()) {
            val previous = verify(rows)
            entry.requireEarlier(previous)
            visit(previous)
            entry = previous
        }
        check(entry.predecessor == null && entry.kind == WitnessKind.ENROLL && entry.head.sequence == 0L)
        return latest
    }

    /** The deployment role alone can provision sequence zero. */
    fun provision(
        fence: Long,
        enrollment: ByteArray,
    ): WitnessHead = transition(null, fence, WitnessKind.ENROLL, enrollment)

    /** PostgreSQL permissions independently constrain the set of transitions available to the caller. */
    fun advance(
        expected: WitnessHead,
        fence: Long,
        kind: WitnessKind,
        evidence: ByteArray,
    ): WitnessHead {
        require(kind != WitnessKind.ENROLL)
        return transition(expected, fence, kind, evidence)
    }

    private fun transition(
        previous: WitnessHead?,
        fence: Long,
        kind: WitnessKind,
        evidence: ByteArray,
    ): WitnessHead {
        val frame = WitnessFrames.encode(pin.identity, previous, fence, kind, evidence)
        val committed = WitnessFrames.decode(frame, pin.identity)
        val ordinaryJoin = kind == WitnessKind.MEMBERSHIP && !pin.custodian
        val normal = ordinaryJoin || kind == WitnessKind.RESERVE || kind == WitnessKind.SETTLE
        if (normal) require(previous?.fence == fence)
        val operation = if (normal) "normal_transition(?, ?, ?, ?, ?, ?)" else "custody_transition(?, ?, ?, ?, ?, ?, ?)"
        val args =
            buildList {
                add(pin.identity.installation)
                add(pin.identity.witness)
                add(previous?.digest?.let(HexFormat.of()::parseHex))
                add(previous?.fence)
                if (!normal) add(fence)
                add(kind.tag)
                add(committed.payload)
            }
        transaction(readOnly = false) { db ->
            db.prepareStatement("SELECT $schema.$operation").use { statement ->
                args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeQuery().use { result ->
                    check(result.next() && HexFormat.of().formatHex(result.getBytes(1)) == committed.head.digest)
                }
            }
        }
        return committed.head
    }

    private fun verify(rows: ResultSet): WitnessEntry {
        check(rows.getInt("protocol") == WitnessFrames.FORMAT && rows.getString("primary_id") == pin.systemIdentifier)
        check(rows.getInt("length") in 1..WitnessFrames.MAX_FRAME)
        val observed = WitnessFrames.decode(rows.getBytes("frame"), pin.identity)
        check(observed.head.digest == HexFormat.of().formatHex(rows.getBytes("digest")))
        check(observed.head.sequence == rows.getLong("sequence") && observed.head.fence == rows.getLong("fence"))
        check(observed.kind.tag == rows.getInt("kind"))
        return observed
    }

    private fun <T> transaction(
        readOnly: Boolean,
        action: (Connection) -> T,
    ): T =
        source.connection.use { db ->
            check(db.autoCommit && db.catalog == pin.target.database)
            val endpoint = URI(db.metaData.url.removePrefix("jdbc:"))
            check(endpoint.host.equals(pin.target.host, ignoreCase = true) && endpoint.port == pin.target.port)
            db.isReadOnly = readOnly
            db.autoCommit = false
            var committed = false
            try {
                verifyPrimary(db)
                checkAccess(db)
                val value = action(db)
                db.commit()
                committed = true
                value
            } finally {
                if (!committed) db.rollback()
            }
        }

    private fun verifyPrimary(db: Connection) {
        val sql =
            """
            SELECT NOT pg_catalog.pg_is_in_recovery()
               AND pg_catalog.current_setting('synchronous_commit') = 'on'
               AND pg_catalog.current_setting('fsync') = 'on'
               AND pg_catalog.current_setting('full_page_writes') = 'on'
               AND pg_catalog.current_setting('server_version_num')::integer >= ?
            """.trimIndent()
        db.prepareStatement(sql).use { statement ->
            statement.setInt(1, MIN_POSTGRES)
            statement.executeQuery().use { rows -> check(rows.next() && rows.getBoolean(1)) }
        }
    }

    private fun checkAccess(db: Connection) {
        val sql =
            """
            SELECT r.rolname = ? AND current_user = session_user
              AND NOT (r.rolsuper OR r.rolcreatedb OR r.rolcreaterole OR r.rolreplication OR r.rolbypassrls)
              AND NOT EXISTS (SELECT FROM pg_catalog.pg_auth_members m WHERE m.member = r.oid)
              AND NOT pg_catalog.has_database_privilege(current_database(), 'CREATE')
              AND NOT pg_catalog.has_schema_privilege(?, 'CREATE')
              AND NOT pg_catalog.has_schema_privilege('public', 'CREATE')
              AND NOT EXISTS (
                  SELECT FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON c.relnamespace = n.oid
                  WHERE n.nspname = ? AND c.relkind = 'r'
                    AND pg_catalog.has_table_privilege(c.oid, 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER')
              )
              AND (SELECT array_agg(p.proname::text ORDER BY p.proname)
                   FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON p.pronamespace = n.oid
                   WHERE n.nspname = ? AND pg_catalog.has_function_privilege(p.oid,'EXECUTE')) = ARRAY[?::text, 'pinned_primary']
            FROM pg_catalog.pg_roles r WHERE r.rolname = session_user
            """.trimIndent()
        db.prepareStatement(sql).use { statement ->
            val transition = if (pin.custodian) "custody_transition" else "normal_transition"
            val parameters = listOf(pin.login, pin.target.schema, pin.target.schema, pin.target.schema, transition)
            parameters.forEachIndexed { index, item -> statement.setString(index + 1, item) }
            statement.executeQuery().use { rows -> check(rows.next() && rows.getBoolean(1)) }
        }
    }

    private companion object {
        const val PREFIX_FETCH = 16
        const val MIN_POSTGRES = 160_000
    }
}
