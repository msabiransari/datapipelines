package co.datapipelines.application.pages

import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.ContentStoreContract
import co.datapipelines.pages.ContentStoreProbeResult
import co.datapipelines.pages.ContentStoreUnavailableException
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.StoreParticipant
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.typesystem.DatapipelinesException
import java.net.URI
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import java.util.UUID

/**
 * Short-lived reader and writer probes for attach, startup with retained bindings, and rotation (P4 A1, r3 H.2.1 & d5).
 *
 * Uses the admission-verified read-only copy of P3's `enrollment_file` (never opening the operator profile), connects
 * with default JDBC transport (T-8), verifies live `system_identifier()`, schema version/checksum, restricted views,
 * routine ownership/grants, role identities and marker, and closes each connection in `finally`.
 */
object ContentStoreProbe {
    /** Resolves and verifies the active current reservation tuple from the admission-verified registry copy. */
    @Suppress("LongParameterList")
    fun requireReservedTuple(
        record: EnrollmentRecord,
        installationId: UUID,
        workspaceId: UUID,
        bindingId: UUID,
        host: String,
        port: Int,
        database: String,
        schema: String,
    ): BindingTuple {
        val server = WitnessLocation.Postgres(host, port, database, schema)
        val matches =
            record.bindings.keys.filter { tuple ->
                tuple.installationId == installationId &&
                    tuple.workspaceId == workspaceId &&
                    tuple.bindingId == bindingId &&
                    tuple.target.server == server
            }
        val tuple = matches.singleOrNull() ?: throw ContentStoreUnavailableException("Content store reservation missing or mismatched")
        // Verify active installation phase and non-null selection entry via EnrollmentRecord.selection.
        record.selection(tuple)
        return tuple
    }

    /** Executes sequential short-lived reader and writer probes inside the caller's static generation reservation. */
    @Suppress("LongParameterList")
    fun verify(
        tuple: BindingTuple,
        generation: Long,
        fleet: PagesCapabilities,
        readerLogin: StoreLogin,
        writerLogin: StoreLogin,
        timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
        expectedChecksum: String? = null,
    ): ContentStoreProbeResult {
        val supported = fleet.schemas["content-store"] ?: throw incompatible(tuple.bindingId, "content-store capability absent")
        val target = tuple.target
        val participant = StoreParticipant(tuple.bindingId, generation)

        val readerObs =
            openShortLived(target.server, readerLogin, timeoutSeconds).use { db ->
                val obs = verifyCommon(db, tuple, participant, supported, expectedChecksum, readerLogin.username)
                verifyReaderConfinement(db, target.server.schema, readerLogin.username)
                obs
            }
        val writerObs =
            openShortLived(target.server, writerLogin, timeoutSeconds).use { db ->
                val obs = verifyCommon(db, tuple, participant, supported, expectedChecksum, writerLogin.username)
                verifyWriterConfinement(db, target.server.schema, writerLogin.username, readerLogin.username)
                obs
            }
        if (readerObs.marker != writerObs.marker || readerObs.schemaVersion != writerObs.schemaVersion) {
            throw ContentStoreUnavailableException("Reader and writer probes disagreed on store state")
        }
        return ContentStoreProbeResult(
            systemIdentifier = target.systemIdentifier,
            schemaVersion = readerObs.schemaVersion,
            checksum = readerObs.checksum,
            marker = readerObs.marker,
            readerRole = readerLogin.username,
            writerRole = writerLogin.username,
        )
    }

    internal fun jdbcUrl(server: WitnessLocation.Postgres): String {
        val uri = URI("postgresql", null, server.host, server.port, "/${server.database}", null, null)
        return "jdbc:${uri.toASCIIString()}"
    }

    private fun openShortLived(
        server: WitnessLocation.Postgres,
        login: StoreLogin,
        timeoutSeconds: Int,
    ): Connection =
        try {
            val props = Properties()
            login.useSecret { user, pass ->
                props.setProperty("user", user)
                props.setProperty("password", pass)
            }
            val bounded = timeoutSeconds.coerceAtLeast(1).toString()
            props.setProperty("connectTimeout", bounded)
            props.setProperty("socketTimeout", bounded)
            DriverManager.getConnection(jdbcUrl(server), props)
        } catch (ex: SQLException) {
            throw ContentStoreUnavailableException("Content store probe connection failed", ex)
        }

    private data class CommonProbe(
        val schemaVersion: Int,
        val checksum: String,
        val marker: ContentMarker,
    )

    @Suppress("LongParameterList")
    private fun verifyCommon(
        db: Connection,
        tuple: BindingTuple,
        participant: StoreParticipant,
        supportedSchemas: IntRange,
        expectedChecksum: String?,
        expectedUser: String,
    ): CommonProbe {
        val schema = tuple.target.server.schema
        val actualUser = singleString(db, "SELECT current_user::text")
        requireAvailable(actualUser == expectedUser, "Unexpected database role identity")

        val fn = ContentStoreContract.qualified(schema, ContentStoreContract.IDENTITY_FUNCTION)
        val liveSystemId = singleString(db, "SELECT $fn()")
        requireAvailable(
            liveSystemId == tuple.target.systemIdentifier,
            "Live server system_identifier disagrees with enrollment reservation",
        )
        return readAndValidateMarker(db, schema, tuple, participant, supportedSchemas, expectedChecksum)
    }

    @Suppress("LongParameterList")
    private fun readAndValidateMarker(
        db: Connection,
        schema: String,
        tuple: BindingTuple,
        participant: StoreParticipant,
        supportedSchemas: IntRange,
        expectedChecksum: String?,
    ): CommonProbe {
        val view = ContentStoreContract.qualified(schema, ContentStoreContract.MARKER_VIEW)
        val sql = "SELECT workspace_id, binding_id, schema_version, checksum, epoch, committed_sequence FROM $view"
        return db.prepareStatement(sql).use { st ->
            st.executeQuery().use { rs ->
                requireAvailable(rs.next(), "Missing workspace marker row")
                val ws = rs.getObject("workspace_id", UUID::class.java)
                val bid = rs.getObject("binding_id", UUID::class.java)
                val version = rs.getInt("schema_version")
                val checksum = rs.getString("checksum")
                val epoch = rs.getLong("epoch")
                val seq = rs.getLong("committed_sequence")
                requireAvailable(!rs.next(), "Multiple workspace marker rows")
                requireAvailable(ws == tuple.workspaceId && bid == tuple.bindingId, "Content marker identity mismatch")
                if (version !in supportedSchemas) {
                    throw incompatible(
                        tuple.bindingId,
                        "Unsupported content store schema version $version; run " +
                            "dp-pages-store migrate --binding ${tuple.bindingId} --migrator-secret-ref <ref>",
                    )
                }
                requireAvailable(expectedChecksum == null || checksum == expectedChecksum, "Content store checksum mismatch")
                val marker = ContentMarker(ContinuityScope(tuple.installationId, tuple.workspaceId), participant, seq, epoch)
                CommonProbe(version, checksum, marker)
            }
        }
    }

    private fun requireAvailable(
        condition: Boolean,
        message: String,
    ) {
        if (!condition) throw ContentStoreUnavailableException(message)
    }

    private fun verifyReaderConfinement(
        db: Connection,
        schema: String,
        readerRole: String,
    ) {
        val pubView = ContentStoreContract.qualified(schema, ContentStoreContract.PUBLISHED_VIEW)
        db.prepareStatement("SELECT 1 FROM $pubView LIMIT 0").use { it.executeQuery().use { } }
        val createAllowed = singleBoolean(db, "SELECT pg_catalog.has_schema_privilege(?, ?, 'CREATE')", readerRole, schema)
        if (createAllowed) throw ContentStoreUnavailableException("Reader role must not hold schema CREATE")
        for (table in ContentStoreContract.tables) {
            val qualified = "$schema.$table"
            val canSelect = singleBoolean(db, "SELECT pg_catalog.has_table_privilege(?, ?, 'SELECT')", readerRole, qualified)
            if (canSelect) throw ContentStoreUnavailableException("Reader role must not hold base table SELECT")
        }
        verifyIdentityRoutineMetadata(db, schema, readerRole, null)
    }

    private fun verifyWriterConfinement(
        db: Connection,
        schema: String,
        writerRole: String,
        readerRole: String,
    ) {
        val createAllowed = singleBoolean(db, "SELECT pg_catalog.has_schema_privilege(?, ?, 'CREATE')", writerRole, schema)
        if (createAllowed) throw ContentStoreUnavailableException("Writer role must not hold schema CREATE")
        verifyIdentityRoutineMetadata(db, schema, readerRole, writerRole)
    }

    private fun verifyIdentityRoutineMetadata(
        db: Connection,
        schema: String,
        readerRole: String,
        writerRole: String?,
    ) {
        val sql =
            """
            SELECT p.prosecdef, r.rolname AS owner_name, p.proconfig,
                   pg_catalog.has_function_privilege('public', p.oid, 'EXECUTE') AS pub_exec,
                   pg_catalog.has_function_privilege(?, p.oid, 'EXECUTE') AS reader_exec
              FROM pg_catalog.pg_proc p
              JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
              JOIN pg_catalog.pg_roles r ON r.oid = p.proowner
             WHERE n.nspname = ? AND p.proname = ?
            """.trimIndent()
        db.prepareStatement(sql).use { st ->
            var idx = 1
            st.setString(idx++, readerRole)
            st.setString(idx++, schema)
            st.setString(idx, ContentStoreContract.IDENTITY_FUNCTION)
            st.executeQuery().use { rs ->
                requireAvailable(rs.next(), "Missing content store identity routine")
                val secDef = rs.getBoolean("prosecdef")
                val owner = rs.getString("owner_name")
                val pubExec = rs.getBoolean("pub_exec")
                val readerExec = rs.getBoolean("reader_exec")
                val config = (rs.getArray("proconfig")?.array as? Array<*>)?.map { it.toString() }.orEmpty()
                val pinnedSearchPath = config.any { it.startsWith("search_path=") && "pg_catalog" in it }
                val privilegesOk = secDef && !pubExec && readerExec && pinnedSearchPath
                val ownerOk = owner != readerRole && owner != writerRole
                requireAvailable(privilegesOk && ownerOk, "Content store identity routine metadata invalid")
            }
        }
    }

    private fun singleString(
        db: Connection,
        sql: String,
    ): String =
        db.prepareStatement(sql).use { st ->
            st.executeQuery().use { rs ->
                if (!rs.next()) throw ContentStoreUnavailableException("Expected single string result")
                rs.getString(1)
            }
        }

    private fun singleBoolean(
        db: Connection,
        sql: String,
        arg1: String,
        arg2: String,
    ): Boolean =
        db.prepareStatement(sql).use { st ->
            st.setString(1, arg1)
            st.setString(2, arg2)
            st.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }

    private fun incompatible(
        bindingId: UUID,
        message: String,
    ): DatapipelinesException =
        DatapipelinesException(
            PagesErrorCodes.PAGE_INCOMPATIBLE,
            message,
            mapOf("binding_id" to bindingId.toString()),
        )

    private const val DEFAULT_TIMEOUT_SECONDS = 5
}
