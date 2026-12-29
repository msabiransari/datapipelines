package co.datapipelines.pages.witness

import co.datapipelines.pages.ContinuityScope
import java.net.URI
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.util.HexFormat
import java.util.UUID
import javax.sql.DataSource

/**
 * PostgreSQL 16+ witness custody-v1 client implementing [WitnessReconciliationPort] and [WitnessCustodyWriter] (Section E).
 * Uses the same pinned [DataSource] and [PrimaryWitnessPin] as [PostgresWitness] (T-5) and enforces P3's base
 * access check plus the 4-row PG 16 E-2 extension verifier in every transaction.
 */
class PostgresCustodyExtension(
    private val source: DataSource,
    private val pin: PrimaryWitnessPin,
    private val expectedRoutineDigests: Map<String, String> = PostgresCustodyVerifier.SHIPPED_ROUTINE_DIGESTS,
) : WitnessReconciliationPort,
    WitnessCustodyWriter {
    private val baseSchemaName = pin.target.schema
    private val extSchemaName = "${baseSchemaName}_custody_v1"
    private val extSchema = quote(extSchemaName)
    private val hex = HexFormat.of()

    override fun recordReport(request: RecordReportRequest): UUID {
        require(pin.custodian) { "recordReport requires custody login" }
        val canonicalPayload = WorkspacePrefix.releasePayload(request.evidenceId, request.holdPosition, request.markers)
        val markersJson = WitnessCoordinates.encode(DirectoryCustodyCodecs.encodeMarkers(request.markers)).decodeToString()
        val participantsJson = WitnessCoordinates.encode(mapOf("items" to request.participants.map { it.toMap() })).decodeToString()
        val inputsDigest =
            DirectoryCustodyCodecs.inputsDigest(
                pin.identity.installation,
                request.workspaceId,
                request.holdGeneration,
                request.holdPosition,
                request.markers,
                request.participants,
                request.manifestDigest,
            )
        val sql = "SELECT $extSchema.record_report(?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?::jsonb, ?, ?)"
        val params =
            listOf<Any?>(
                pin.identity.installation,
                pin.identity.witness,
                hex.parseHex(request.expectedHead.digest),
                request.evidenceId,
                request.workspaceId,
                request.holdGeneration,
                request.holdPosition,
                markersJson,
                canonicalPayload,
                participantsJson,
                request.manifestDigest,
                inputsDigest,
            )
        return tx(readOnly = false) { db ->
            db.prepareStatement(sql).use { st ->
                bindAll(st, params)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.getObject(1, UUID::class.java)
                }
            }
        }
    }

    override fun appendRegisteredMigrationPin(
        expectedHead: WitnessHead,
        pin: RegisteredMigrationPin,
    ): WitnessHead {
        val targetPin = this.pin
        require(targetPin.custodian && pin.installationId == targetPin.identity.installation)
        val payload = pin.encode()
        val sql = "SELECT $extSchema.append_registered_migration_pin(?, ?, ?, ?, ?, ?, ?, ?, ?)"
        val params =
            listOf<Any?>(
                targetPin.identity.installation,
                targetPin.identity.witness,
                hex.parseHex(expectedHead.digest),
                expectedHead.fence,
                pin.workspaceId,
                pin.bindingId,
                pin.bindingGeneration,
                pin.operationId,
                payload,
            )
        val digestHex =
            tx(readOnly = false) { db ->
                db.prepareStatement(sql).use { st ->
                    bindAll(st, params)
                    st.executeQuery().use { rs ->
                        check(rs.next())
                        hex.formatHex(rs.getBytes(1))
                    }
                }
            }
        val expectedFrame =
            WitnessFrames.encode(
                targetPin.identity,
                expectedHead,
                expectedHead.fence,
                WitnessKind.MEMBERSHIP,
                payload,
                format = WitnessFrames.MAX_FORMAT,
            )
        val expectedNewHead = WitnessFrames.decode(expectedFrame, targetPin.identity).head
        if (digestHex == expectedNewHead.digest) return expectedNewHead
        return findHeadByDigest(digestHex)
    }

    override fun findReport(evidenceId: UUID): WitnessReportRecord? =
        tx(readOnly = true) { db ->
            val sql =
                "SELECT evidence_id, installation, workspace_id, hold_generation, hold_position, " +
                    "markers_json::text AS markers_text, participants_json::text AS participants_text, " +
                    "manifest_digest, consumed_by FROM $extSchema.find_report(?, ?, ?)"
            db.prepareStatement(sql).use { st ->
                bindAll(st, listOf(pin.identity.installation, pin.identity.witness, evidenceId))
                st.executeQuery().use { rs ->
                    if (!rs.next()) return@tx null
                    val inst = rs.getObject("installation", UUID::class.java)
                    val ws = rs.getObject("workspace_id", UUID::class.java)
                    val eid = rs.getObject("evidence_id", UUID::class.java)
                    val holdGen = rs.getObject("hold_generation", UUID::class.java)
                    val holdPos = rs.getObject("hold_position", UUID::class.java)
                    val markersMap = WitnessCoordinates.document(rs.getString("markers_text").toByteArray())
                    val markers = DirectoryCustodyCodecs.decodeMarkers(ContinuityScope(inst, ws), markersMap)
                    val participants = decodeParticipants(rs.getString("participants_text"))
                    WitnessReportRecord(
                        evidenceId = eid,
                        installation = inst,
                        workspaceId = ws,
                        holdGeneration = holdGen,
                        holdPosition = holdPos,
                        markers = markers,
                        canonicalReleasePayload = WorkspacePrefix.releasePayload(eid, holdPos, markers),
                        participants = participants,
                        manifestDigest = rs.getString("manifest_digest"),
                        consumedBy = rs.getObject("consumed_by", UUID::class.java),
                    )
                }
            }
        }

    override fun pendingOperation(evidenceId: UUID): UUID? =
        tx(readOnly = true) { db ->
            db.prepareStatement("SELECT $extSchema.pending_reconciliation(?, ?, ?)").use { st ->
                bindAll(st, listOf(pin.identity.installation, pin.identity.witness, evidenceId))
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.getObject(1, UUID::class.java)
                }
            }
        }

    override fun beginReconciliation(
        report: WitnessReportRecord,
        siteId: UUID,
        expectedRevision: Long,
        operationId: UUID,
    ): UUID =
        tx(readOnly = false) { db ->
            // D2a-arg: the witness is asked about its own installation; a report naming another one is an L4 refusal, after L1-L3.
            if (report.installation != pin.identity.installation) {
                throw WitnessRefusedException("Recovery report belongs to another installation")
            }
            val sql = "SELECT $extSchema.begin_reconciliation(?, ?, ?, ?, ?, ?, ?, ?, ?)"
            val params =
                listOf<Any?>(
                    pin.identity.installation,
                    pin.identity.witness,
                    report.evidenceId,
                    report.workspaceId,
                    report.holdGeneration,
                    report.manifestDigest,
                    siteId,
                    expectedRevision,
                    operationId,
                )
            db.prepareStatement(sql).use { st ->
                bindAll(st, params)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.getObject(1, UUID::class.java)
                }
            }
        }

    override fun recordStep(
        operationId: UUID,
        key: String,
        value: ByteArray,
    ) {
        tx(readOnly = false) { db ->
            db.prepareStatement("SELECT $extSchema.record_step(?, ?, ?, ?, ?)").use { st ->
                bindAll(st, listOf(pin.identity.installation, pin.identity.witness, operationId, key, value))
                st.executeQuery().close()
            }
        }
    }

    override fun consumeReport(
        evidenceId: UUID,
        operationId: UUID,
    ) {
        tx(readOnly = false) { db ->
            db.prepareStatement("SELECT $extSchema.consume_report(?, ?, ?, ?)").use { st ->
                bindAll(st, listOf(pin.identity.installation, pin.identity.witness, evidenceId, operationId))
                st.executeQuery().close()
            }
        }
    }

    override fun reconciledRelease(
        evidenceId: UUID,
        operationId: UUID,
        proposedPayload: ByteArray,
    ): WitnessHead {
        val digestHex =
            tx(readOnly = false) { db ->
                db.prepareStatement("SELECT $extSchema.reconciled_release(?, ?, ?, ?, ?)").use { st ->
                    bindAll(st, listOf(pin.identity.installation, pin.identity.witness, evidenceId, operationId, proposedPayload))
                    st.executeQuery().use { rs ->
                        check(rs.next())
                        hex.formatHex(rs.getBytes(1))
                    }
                }
            }
        return findHeadByDigest(digestHex)
    }

    override fun operationView(
        evidenceId: UUID?,
        operationId: UUID?,
    ): WitnessOperationView? =
        tx(readOnly = true) { db ->
            db.prepareStatement("SELECT $extSchema.operation_view(?, ?, ?, ?)::text").use { st ->
                bindAll(st, listOf(pin.identity.installation, pin.identity.witness, evidenceId, operationId))
                st.executeQuery().use { rs ->
                    check(rs.next())
                    val json = rs.getString(1) ?: return@tx null
                    decodeOperationView(json)
                }
            }
        }

    override fun liveOperation(workspaceId: UUID): LiveWorkspaceOperation? =
        tx(readOnly = true) { db ->
            db.prepareStatement("SELECT $extSchema.live_operation(?, ?, ?)::text").use { st ->
                bindAll(st, listOf(pin.identity.installation, pin.identity.witness, workspaceId))
                st.executeQuery().use { rs ->
                    check(rs.next())
                    val json = rs.getString(1) ?: return@tx null
                    val doc = WitnessCoordinates.document(json.toByteArray())
                    LiveWorkspaceOperation(
                        evidenceId = UUID.fromString(requireNotNull(doc["evidence_id"] as? String)),
                        operationId = UUID.fromString(requireNotNull(doc["operation_id"] as? String)),
                        siteId = UUID.fromString(requireNotNull(doc["site_id"] as? String)),
                        expectedRevision = requireNotNull(doc["expected_revision"] as? Long),
                    )
                }
            }
        }

    override fun lookupRegisteredMigrationPin(
        workspaceId: UUID,
        bindingId: UUID,
        bindingGeneration: Long,
    ): RegisteredMigrationPin? =
        tx(readOnly = true) { db ->
            db.prepareStatement("SELECT $extSchema.lookup_registered_migration_pin(?, ?, ?, ?, ?)").use { st ->
                bindAll(st, listOf(pin.identity.installation, pin.identity.witness, workspaceId, bindingId, bindingGeneration))
                st.executeQuery().use { rs ->
                    check(rs.next())
                    val bytes = rs.getBytes(1) ?: return@tx null
                    RegisteredMigrationPin.decodePayload(bytes)
                }
            }
        }

    override fun readCutover(): CutoverPin =
        tx(readOnly = true) { db ->
            db.prepareStatement("SELECT cutover_sequence, cutover_digest FROM $extSchema.read_cutover(?, ?)").use { st ->
                bindAll(st, listOf(pin.identity.installation, pin.identity.witness))
                st.executeQuery().use { rs ->
                    check(rs.next())
                    CutoverPin(rs.getLong("cutover_sequence"), rs.getBytes("cutover_digest")?.let(hex::formatHex))
                }
            }
        }

    fun verifyConsistency(): Boolean =
        tx(readOnly = true) { db ->
            db.prepareStatement("SELECT $extSchema.verify_extension_consistency(?, ?)").use { st ->
                bindAll(st, listOf(pin.identity.installation, pin.identity.witness))
                st.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
            }
        }

    /** Explicitly verify the PG 16 E-2 4-row invariant on a fresh connection. */
    fun verifyInstalled() {
        tx(readOnly = true) { _ -> Unit }
    }

    private fun findHeadByDigest(digestHex: String): WitnessHead {
        var found: WitnessHead? = null
        val tip =
            PostgresWitness(source, pin).replay { entry ->
                if (entry.head.digest == digestHex) found = entry.head
            }
        return found ?: tip
    }

    @Suppress("TooGenericExceptionCaught") // JDBC/URI/verify failures surface as typed witness errors.
    private fun <T> tx(
        readOnly: Boolean,
        action: (Connection) -> T,
    ): T =
        try {
            runInConnection(readOnly, action)
        } catch (failure: Exception) {
            throw mapFailure(failure)
        }

    private fun <T> runInConnection(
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
                // The catalog check takes milliseconds to run and seconds to compile, which would eat the caller's socket limit.
                db.createStatement().use { it.execute("SET LOCAL jit = off") }
                PostgresCustodyVerifier.verify(db, pin, baseSchemaName, extSchemaName, expectedRoutineDigests)
                val value = action(db)
                db.commit()
                committed = true
                value
            } finally {
                if (!committed) runCatching { db.rollback() }
            }
        }

    private fun mapFailure(failure: Exception): RuntimeException =
        when (failure) {
            is WitnessRefusedException, is WitnessHeadChangedException, is WitnessUnavailableException -> {
                failure
            }

            is SQLException -> {
                when (failure.sqlState) {
                    "P0001" -> WitnessRefusedException("Witness custody refusal", failure)
                    "P0003" -> WitnessHeadChangedException(failure)
                    else -> WitnessUnavailableException("Witness SQL failure (${failure.sqlState})", failure)
                }
            }

            else -> {
                WitnessUnavailableException("Witness failure: ${failure.javaClass.simpleName}", failure)
            }
        }

    private fun bindAll(
        st: PreparedStatement,
        values: List<Any?>,
    ) {
        values.forEachIndexed { idx, value ->
            when (value) {
                is ByteArray -> st.setBytes(idx + 1, value)
                else -> st.setObject(idx + 1, value)
            }
        }
    }

    private fun decodeParticipants(json: String): List<ReportParticipant> {
        val doc = WitnessCoordinates.document(json.toByteArray())
        val items = requireNotNull(doc["items"] as? List<*>)
        return items.map { ReportParticipant.fromMap(requireNotNull(it as? Map<*, *>)) }
    }

    private fun decodeOperationView(json: String): WitnessOperationView {
        val doc = WitnessCoordinates.document(json.toByteArray())
        val participantsRaw = requireNotNull(doc["participants"] as? Map<*, *>)
        val items = requireNotNull(participantsRaw["items"] as? List<*>)
        val stepsRaw = requireNotNull(doc["steps"] as? Map<*, *>)
        val steps = stepsRaw.entries.associate { (k, v) -> (k as String) to hex.parseHex(v as String) }
        return WitnessOperationView(
            evidenceId = UUID.fromString(requireNotNull(doc["evidence_id"] as? String)),
            operationId = (doc["operation_id"] as? String)?.let(UUID::fromString),
            workspaceId = UUID.fromString(requireNotNull(doc["workspace_id"] as? String)),
            siteId = (doc["site_id"] as? String)?.let(UUID::fromString),
            expectedRevision = doc["expected_revision"] as? Long,
            holdGeneration = UUID.fromString(requireNotNull(doc["hold_generation"] as? String)),
            manifestDigest = requireNotNull(doc["manifest_digest"] as? String),
            participants = items.map { ReportParticipant.fromMap(requireNotNull(it as? Map<*, *>)) },
            steps = steps,
            consumed = requireNotNull(doc["consumed"] as? Boolean),
            current = requireNotNull(doc["current"] as? Boolean),
            releasedAtSequence = doc["released_at_sequence"] as? Long,
        )
    }

    private fun quote(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""
}

/**
 * Live PG 16 E-2 4-row verifier run inside every runtime and custody extension transaction.
 * Uses pg_catalog directly so operational logins need zero table privileges on ext_nsp.
 */
internal object PostgresCustodyVerifier {
    private const val MIN_POSTGRES = 160_000

    /**
     * SHA-256 of every shipped custody-v1 routine body, with the two schema names normalised. Changing a routine in
     * `witness/custody-v1/install.sql` changes its row here; the PostgreSQL suite pins both to a fresh installation.
     */
    val SHIPPED_ROUTINE_DIGESTS: Map<String, String> =
        mapOf(
            "append_registered_migration_pin" to
                "81ae311cff6787dbad7b04791975c964c8bc8bf62fc0bdcb0e19f6e8e59bc063",
            "begin_reconciliation" to
                "5fea8d2a9bef337de99fd98e4793ba531126a2d4afa388b4a18751795470e036",
            "consume_report" to
                "0966bb525dd43a9f4d2e409b2bfefe6b0907fd123b766bd92318540a1a59828f",
            "evaluate_workspace_hold" to
                "d6765410306419756637c357f3cd94e305b010869314eee5f63d3f330ce83690",
            "find_report" to
                "e20fbd4a3d15d5ff3bbe12988ad730aed592db40a395921f349c969566f4e28c",
            "guard_immutable_cutover" to
                "5b9493389ae4e8b4c2ba1ee05d0cbb963704edfa0dd4b18a58bca314c08437ae",
            "guard_post_cutover_release" to
                "0d47cd6b6d54db82301a56cdd963a213c1f2aa9cd9b9b15df716c7cfc3bf6ae2",
            "is_current_report" to
                "f7fff1cd3efd9aef747bc3ba66ce745e64443f4f68c84255822774ced44ff3b1",
            "live_operation" to
                "fcd4eafb29bd895760956ac4d36c8ab3477a1ec8e7160857a3f215e67f375c0d",
            "lookup_registered_migration_pin" to
                "6c2ab0cd57420c17cdac29331cea855ad6621178c38e081b233ddbb1c98fbec2",
            "operation_view" to
                "5be789369154aa2b5e8f8cd3a87d6913668ea8a3fd4c1190767b8880a03769c8",
            "pending_reconciliation" to
                "b26e0bae02481831ab0e9d34f20452f0b1fcca46bdbebe09ded3fdecd227e28f",
            "read_cutover" to
                "7ea0d58dd20dbe27f3aa8b2d2e607f3c1734320ecfa1b50d643289981a9f0a31",
            "reconciled_release" to
                "8d346a739c7b38f85c55b671ada111fab4646a0746209ab2868c89359321a812",
            "record_report" to
                "6e799a1215c89e3bb88ee1edf76052b54d4f9123eaafd42442575c496d78a926",
            "record_step" to
                "eca59097b16f3ce36100171b3c8ba4f9b6029385327ba7de76bc028fd4648314",
            "verify_extension_consistency" to
                "ce33192709003d66416cd1bea3762f11ec814c85c34f04a99a0a5387d87420c8",
        )

    private val BASE_SQL =
        """
        SELECT NOT pg_catalog.pg_is_in_recovery()
           AND pg_catalog.current_setting('synchronous_commit') = 'on'
           AND pg_catalog.current_setting('fsync') = 'on'
           AND pg_catalog.current_setting('full_page_writes') = 'on'
           AND pg_catalog.current_setting('server_version_num')::integer >= $MIN_POSTGRES
           AND r.rolname = ? AND current_user = session_user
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
                WHERE n.nspname = ? AND pg_catalog.has_function_privilege(p.oid, 'EXECUTE')) = ARRAY[?::text, 'pinned_primary']
        FROM pg_catalog.pg_roles r WHERE r.rolname = session_user
        """.trimIndent()

    private val E2_SQL =
        """
        WITH base_ns AS (
            SELECT oid AS base_oid, nspowner AS owner_oid FROM pg_catalog.pg_namespace WHERE nspname = ?
        ),
        ext_ns AS (
            SELECT oid AS ext_oid, nspowner AS ext_owner_oid, nspacl FROM pg_catalog.pg_namespace WHERE nspname = ?
        ),
        rt_role AS (
            SELECT r.oid AS rt_oid
            FROM base_ns b
            JOIN pg_catalog.pg_proc p ON p.pronamespace = b.base_oid AND p.proname = 'normal_transition'
            JOIN pg_catalog.pg_roles r ON pg_catalog.has_function_privilege(r.oid, p.oid, 'EXECUTE')
            WHERE r.oid <> b.owner_oid AND NOT r.rolsuper
        ),
        op_role AS (
            SELECT r.oid AS op_oid
            FROM base_ns b
            JOIN pg_catalog.pg_proc p ON p.pronamespace = b.base_oid AND p.proname = 'custody_transition'
            JOIN pg_catalog.pg_roles r ON pg_catalog.has_function_privilege(r.oid, p.oid, 'EXECUTE')
            WHERE r.oid <> b.owner_oid AND NOT r.rolsuper
        ),
        ids AS MATERIALIZED (
            SELECT b.base_oid, b.owner_oid, e.ext_oid, e.ext_owner_oid, e.nspacl, rt.rt_oid, op.op_oid
            FROM base_ns b, ext_ns e, rt_role rt, op_role op
            WHERE (SELECT count(*) FROM rt_role) = 1 AND (SELECT count(*) FROM op_role) = 1
        ),
        ext_tabs AS MATERIALIZED (
            SELECT c.oid, c.relname, c.relkind, c.relowner, c.relacl
            FROM pg_catalog.pg_class c, ids i
            WHERE c.relnamespace = i.ext_oid AND c.relkind IN ('r','v','m','p')
        ),
        ext_procs AS MATERIALIZED (
            SELECT p.oid, p.proname, p.proowner, p.prosecdef, p.proconfig, p.proacl
            FROM pg_catalog.pg_proc p, ids i
            WHERE p.pronamespace = i.ext_oid
        ),
        expected(rt_fns, op_fns, all_fns, all_tabs) AS MATERIALIZED (
            VALUES (
                ARRAY['begin_reconciliation','consume_report','find_report','live_operation',
                      'lookup_registered_migration_pin','operation_view','pending_reconciliation',
                      'read_cutover','reconciled_release','record_step','verify_extension_consistency']::text[],
                ARRAY['append_registered_migration_pin','find_report','live_operation',
                      'lookup_registered_migration_pin','operation_view','pending_reconciliation',
                      'read_cutover','record_report','verify_extension_consistency']::text[],
                ARRAY['append_registered_migration_pin','begin_reconciliation','consume_report',
                      'evaluate_workspace_hold','find_report','guard_immutable_cutover',
                      'guard_post_cutover_release','is_current_report','live_operation',
                      'lookup_registered_migration_pin','operation_view','pending_reconciliation',
                      'read_cutover','reconciled_release','record_report',
                      'record_step','verify_extension_consistency']::text[],
                ARRAY['cutover','extension_meta','reconciliation_consumed',
                      'reconciliation_pending','reconciliation_steps','recovery_reports']::text[]
            )
        ),
        row1 AS (
            SELECT
                i.ext_owner_oid = i.owner_oid
                AND i.owner_oid NOT IN (i.rt_oid, i.op_oid) AND i.rt_oid <> i.op_oid
                AND (SELECT array_agg(c.relname::text ORDER BY c.relname) FROM ext_tabs c) = x.all_tabs
                AND NOT EXISTS (SELECT 1 FROM ext_tabs c WHERE c.relkind = 'r' AND c.relowner <> i.owner_oid)
                AND (SELECT array_agg(p.proname::text ORDER BY p.proname) FROM ext_procs p) = x.all_fns
                AND NOT EXISTS (
                    SELECT 1 FROM ext_procs p
                    WHERE p.proowner <> i.owner_oid OR NOT p.prosecdef OR p.proconfig IS NULL
                       OR NOT EXISTS (SELECT 1 FROM unnest(p.proconfig) cfg WHERE cfg LIKE 'search_path=%pg_catalog%pg_temp%')
                )
                AND EXISTS (
                    SELECT 1 FROM pg_catalog.pg_trigger t
                    JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
                    JOIN ext_procs p ON p.oid = t.tgfoid
                    WHERE c.relnamespace = i.base_oid AND c.relname = 'journal'
                      AND t.tgname = 'trg_custody_v1_post_cutover_release'
                      AND t.tgenabled = 'O' AND NOT t.tgisinternal
                      AND (t.tgtype & 2) <> 0 AND (t.tgtype & 4) <> 0
                      AND p.proname = 'guard_post_cutover_release' AND p.proowner = i.owner_oid
                )
                AND EXISTS (
                    SELECT 1 FROM pg_catalog.pg_constraint con JOIN ext_tabs c ON c.oid = con.conrelid
                    WHERE c.relname = 'reconciliation_pending'
                      AND con.contype = 'u' AND con.conname = 'uq_reconciliation_pending_operation'
                )
                AND EXISTS (
                    SELECT 1 FROM pg_catalog.pg_constraint con JOIN ext_tabs c ON c.oid = con.conrelid
                    WHERE c.relname = 'reconciliation_pending'
                      AND con.contype = 'f' AND con.conname = 'fk_reconciliation_pending_report'
                ) AS ok1
            FROM ids i, expected x
        ),
        row2 AS (
            SELECT
                NOT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_roles r
                    WHERE r.oid IN (i.rt_oid, i.op_oid)
                      AND (NOT r.rolcanlogin OR r.rolsuper OR r.rolcreatedb OR r.rolcreaterole OR r.rolreplication OR r.rolbypassrls
                           OR EXISTS (SELECT 1 FROM pg_catalog.pg_auth_members m WHERE m.member = r.oid)
                           OR NOT pg_catalog.has_schema_privilege(r.oid, i.ext_oid, 'USAGE')
                           OR pg_catalog.has_schema_privilege(r.oid, i.ext_oid, 'CREATE'))
                )
                AND NOT EXISTS (
                    SELECT 1 FROM ext_tabs c, (VALUES (i.rt_oid), (i.op_oid)) AS ops(oid)
                    WHERE c.relkind = 'r'
                      AND (pg_catalog.has_table_privilege(ops.oid, c.oid, 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER')
                           OR pg_catalog.has_any_column_privilege(ops.oid, c.oid, 'SELECT, INSERT, UPDATE, REFERENCES'))
                )
                AND (SELECT array_agg(p.proname::text ORDER BY p.proname) FROM ext_procs p
                     WHERE pg_catalog.has_function_privilege(i.rt_oid, p.oid, 'EXECUTE')) = x.rt_fns
                AND (SELECT array_agg(p.proname::text ORDER BY p.proname) FROM ext_procs p
                     WHERE pg_catalog.has_function_privilege(i.op_oid, p.oid, 'EXECUTE')) = x.op_fns AS ok2
            FROM ids i, expected x
        ),
        row3 AS (
            SELECT
                NOT EXISTS (
                    SELECT 1 FROM LATERAL pg_catalog.aclexplode(coalesce(i.nspacl, pg_catalog.acldefault('n', i.owner_oid))) a
                    WHERE a.grantee <> i.owner_oid
                      AND NOT (a.grantee IN (i.rt_oid, i.op_oid) AND a.privilege_type = 'USAGE' AND NOT a.is_grantable)
                )
                AND NOT EXISTS (
                    SELECT 1 FROM ext_tabs c,
                         LATERAL pg_catalog.aclexplode(coalesce(c.relacl, pg_catalog.acldefault('r', c.relowner))) a
                    WHERE c.relkind = 'r' AND a.grantee <> i.owner_oid
                )
                AND NOT EXISTS (
                    SELECT 1 FROM ext_tabs c JOIN pg_catalog.pg_attribute att ON att.attrelid = c.oid
                    CROSS JOIN LATERAL pg_catalog.aclexplode(att.attacl) a
                    WHERE c.relkind = 'r' AND att.attnum > 0 AND NOT att.attisdropped
                      AND att.attacl IS NOT NULL AND a.grantee <> i.owner_oid
                )
                AND NOT EXISTS (
                    SELECT 1 FROM ext_procs p,
                         LATERAL pg_catalog.aclexplode(coalesce(p.proacl, pg_catalog.acldefault('f', p.proowner))) a
                    WHERE a.grantee <> i.owner_oid
                      AND NOT (a.privilege_type = 'EXECUTE' AND NOT a.is_grantable AND (
                          (a.grantee = i.rt_oid AND p.proname = ANY(x.rt_fns))
                          OR (a.grantee = i.op_oid AND p.proname = ANY(x.op_fns))
                      ))
                )
                AND NOT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_default_acl d, LATERAL pg_catalog.aclexplode(d.defaclacl) a
                    WHERE (d.defaclnamespace = i.ext_oid OR (d.defaclnamespace = 0 AND d.defaclrole = i.owner_oid))
                      AND a.grantee <> i.owner_oid
                ) AS ok3
            FROM ids i, expected x
        ),
        row4 AS (
            SELECT NOT EXISTS (
                WITH RECURSIVE assumed(role_oid) AS (
                    SELECT r.oid FROM pg_catalog.pg_roles u
                    JOIN pg_catalog.pg_roles r
                      ON r.oid = u.oid
                      OR (EXISTS (SELECT 1 FROM pg_catalog.pg_auth_members m WHERE m.member = u.oid)
                          AND (pg_catalog.pg_has_role(u.oid, r.oid, 'USAGE')
                               OR pg_catalog.pg_has_role(u.oid, r.oid, 'SET')))
                    WHERE u.rolcanlogin AND NOT u.rolsuper AND u.oid NOT IN (i.owner_oid, i.rt_oid, i.op_oid)
                    UNION
                    SELECT r.oid FROM assumed a
                    JOIN pg_catalog.pg_auth_members m ON m.member = a.role_oid
                    JOIN pg_catalog.pg_roles r
                      ON (m.inherit_option AND pg_catalog.pg_has_role(m.roleid, r.oid, 'USAGE'))
                      OR (m.admin_option AND (pg_catalog.pg_has_role(m.roleid, r.oid, 'USAGE')
                                              OR pg_catalog.pg_has_role(m.roleid, r.oid, 'SET')))
                )
                SELECT 1 FROM assumed a JOIN pg_catalog.pg_roles t ON t.oid = a.role_oid
                WHERE t.oid = i.owner_oid OR t.rolsuper
                   OR pg_catalog.has_schema_privilege(t.oid, i.ext_oid, 'USAGE, CREATE')
                   OR EXISTS (
                       SELECT 1 FROM ext_tabs c WHERE c.relkind = 'r'
                         AND (pg_catalog.has_table_privilege(t.oid, c.oid, 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER')
                              OR pg_catalog.has_any_column_privilege(t.oid, c.oid, 'SELECT, INSERT, UPDATE, REFERENCES'))
                   )
                   OR EXISTS (
                       SELECT 1 FROM ext_procs p
                       WHERE pg_catalog.has_function_privilege(t.oid, p.oid, 'EXECUTE')
                   )
            ) AS ok4
            FROM ids i
        )
        SELECT r1.ok1 AND r2.ok2 AND r3.ok3 AND r4.ok4 FROM row1 r1, row2 r2, row3 r3, row4 r4
        """.trimIndent()

    fun verify(
        db: Connection,
        pin: PrimaryWitnessPin,
        baseSchema: String,
        extSchema: String,
        expectedRoutineDigests: Map<String, String>,
    ) {
        verifyDurableAndBase(db, pin, baseSchema)
        verifyExtensionRows(db, baseSchema, extSchema)
        verifyRoutineDigests(db, baseSchema, extSchema, expectedRoutineDigests)
    }

    private fun verifyDurableAndBase(
        db: Connection,
        pin: PrimaryWitnessPin,
        baseSchema: String,
    ) {
        val transition = if (pin.custodian) "custody_transition" else "normal_transition"
        val params = listOf(pin.login, baseSchema, baseSchema, baseSchema, transition)
        db.prepareStatement(BASE_SQL).use { st ->
            params.forEachIndexed { idx, value -> st.setString(idx + 1, value) }
            st.executeQuery().use { rs ->
                if (!rs.next() || !rs.getBoolean(1)) throw WitnessUnavailableException("Base witness check failed")
            }
        }
    }

    private fun verifyExtensionRows(
        db: Connection,
        baseSchema: String,
        extSchema: String,
    ) {
        db.prepareStatement(E2_SQL).use { st ->
            st.setString(1, baseSchema)
            st.setString(2, extSchema)
            st.executeQuery().use { rs ->
                if (!rs.next() || !rs.getBoolean(1)) {
                    throw WitnessUnavailableException("PG 16 E-2 extension verifier failed")
                }
            }
        }
    }

    private fun verifyRoutineDigests(
        db: Connection,
        baseSchema: String,
        extSchema: String,
        expected: Map<String, String>,
    ) {
        val ext = schemaQualifier(extSchema)
        val base = schemaQualifier(baseSchema)
        val observed =
            routineBodies(db, extSchema).mapValues { (_, body) ->
                val normalized = body.replace(ext, "<EXT>").replace(base, "<BASE>")
                DirectoryCustodyFiles.sha256Hex(normalized.toByteArray(Charsets.UTF_8))
            }
        if (observed != expected) throw WitnessUnavailableException("PG 16 E-2 routine body digest drift")
    }

    private fun routineBodies(
        db: Connection,
        extSchema: String,
    ): Map<String, String> {
        val sql =
            """
            SELECT p.proname, p.prosrc
              FROM pg_catalog.pg_proc p
              JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
             WHERE n.nspname = ?
             ORDER BY p.proname
            """.trimIndent()
        val bodies = mutableListOf<Pair<String, String>>()
        db.prepareStatement(sql).use { st ->
            st.setString(1, extSchema)
            st.executeQuery().use { rs -> while (rs.next()) bodies += rs.getString(1) to rs.getString(2) }
        }
        if (bodies.distinctBy { it.first }.size != bodies.size) throw WitnessUnavailableException("PG 16 E-2 routine overload drift")
        return bodies.toMap()
    }

    /** Matches a schema only where it qualifies a name, so a schema called like a column (`witness`) cannot skew a digest. */
    private fun schemaQualifier(schema: String): Regex {
        val quoted = "\"" + schema.replace("\"", "\"\"") + "\""
        return Regex("(?<![A-Za-z0-9_$\"])(?:" + Regex.escape(quoted) + "|" + Regex.escape(schema) + ")(?=\\.)")
    }
}
