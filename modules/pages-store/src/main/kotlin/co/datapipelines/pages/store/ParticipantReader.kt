package co.datapipelines.pages.store

import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.MetadataMarker
import co.datapipelines.pages.ReceiptRow
import co.datapipelines.pages.StoreParticipant
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WorkspaceStep
import java.security.MessageDigest
import java.sql.Connection
import java.sql.ResultSet
import java.util.HexFormat
import java.util.UUID

/** The rows one participant holds for one workspace, read in one snapshot and compared by content, never by count alone. */
internal class ParticipantReader private constructor(
    private val db: Connection,
    private val scope: ContinuityScope,
    private val store: StoreParticipant?,
    private val schema: String,
) {
    private val quoted = "\"${schema.replace("\"", "\"\"")}\""

    fun metadataMarker(): MetadataMarker? {
        val marker = WorkspaceJournal(db).observe(scope) ?: return null
        if (marker.firstUse != null) hold()
        verifySiteRevisions()
        return marker
    }

    private fun verifySiteRevisions() {
        var latest: Long? = null
        val fields =
            "operation_id, reserved_sequence, status, resulting_site_revision, receipt_json->>'writer' AS writer_raw, " +
                "receipt_json->>'installation_id' AS installation_raw, receipt_json->>'metadata_epoch' AS epoch_raw, " +
                "receipt_json->>'binding_id' AS binding_raw, receipt_json->>'binding_generation' AS generation_raw"
        val receipts = "SELECT $fields FROM public.site_operations WHERE workspace_id = ? ORDER BY reserved_sequence"
        select(receipts, listOf(scope.workspaceId)) { row ->
            val raw =
                ReceiptRow(
                    row.getObject("operation_id", UUID::class.java),
                    row.getLong("reserved_sequence"),
                    row.getString("status"),
                    row.getObject("resulting_site_revision", Long::class.javaObjectType),
                    row.getString("writer_raw"),
                    row.getString("installation_raw"),
                    row.getString("epoch_raw"),
                    row.getString("binding_raw"),
                    row.getString("generation_raw"),
                )
            if (raw.strict(scope) == null) hold()
            raw.siteRevision?.let { latest = maxOf(latest ?: 0L, it) }
        }
        val expected = latest ?: return
        val sql =
            "SELECT count(*), max(revision), NOT EXISTS (SELECT 1 FROM public.site_content_stores " +
                "WHERE workspace_id = ? AND credential_generation > 1) FROM public.sites WHERE workspace_id = ?"
        select(sql, listOf(scope.workspaceId, scope.workspaceId)) { row ->
            val revision = row.getLong(2)
            val singleUnrotated = row.getLong(1) == 1L && row.getBoolean(UNROTATED)
            if (revision < expected || (singleUnrotated && revision != expected)) hold()
        }
    }

    fun contentMarker(): ContentMarker? = ContentStoreJournal(db, schema).observeMarker(scope, checkNotNull(store))

    fun systemIdentifier(): String {
        val control = "SELECT system_identifier::text FROM pg_catalog.pg_control_system()"
        var found: String? = null
        select(if (store == null) control else "SELECT $quoted.system_identifier()", emptyList()) { found = it.getString(1) }
        return found ?: hold()
    }

    /**
     * The RFC 8785 digest of the receipt rows after [after], which must be exactly the operations that [expected] lists.
     * [through] is null for the end of the receipt history, where a surplus row is as wrong as a missing one.
     */
    fun receipts(
        expected: List<WorkspaceStep>,
        after: Long,
        through: Long?,
    ): ManifestReceiptsSummary? {
        val digest = MessageDigest.getInstance("SHA-256").apply { update('['.code.toByte()) }
        var index = 0
        select(receiptSql(), listOfNotNull(scope.workspaceId.takeIf { store == null }, after, through ?: Long.MAX_VALUE)) { row ->
            val step = expected.getOrNull(index) ?: hold()
            if (!proves(row, step)) hold()
            if (index > 0) digest.update(','.code.toByte())
            digest.update(SignedManifest.canonicalJson(plain(WitnessCoordinates.document(row.getString("body").toByteArray()))))
            index++
        }
        if (index != expected.size) hold()
        if (expected.isEmpty()) return null
        digest.update(']'.code.toByte())
        return ManifestReceiptsSummary(sequence(expected.first()), sequence(expected.last()), HEX.formatHex(digest.digest()))
    }

    /** A digest of every row an attached participant serves from. It shows a changed pin whose marker did not move. */
    fun state(): ByteArray {
        val tables =
            (if (store == null) METADATA else CONTENT).map { (name, projection) ->
                val digest = MessageDigest.getInstance("SHA-256")
                var rows = 0L
                val inner = projection.replace("{schema}", quoted)
                val sql =
                    "SELECT encode(sha256(convert_to(to_jsonb(r)::text, 'UTF8')), 'hex') COLLATE \"C\" AS digest FROM ($inner) r ORDER BY 1"
                select(sql, listOfNotNull(scope.workspaceId.takeIf { store == null })) { row ->
                    digest.update(row.getString(1).toByteArray())
                    rows++
                }
                mapOf("name" to name, "rows" to rows.toString(), "sha256" to HEX.formatHex(digest.digest()))
            }
        return SignedManifest.canonicalJson(
            mapOf(
                "format" to 1L,
                "workspace_id" to scope.workspaceId.toString(),
                "role" to if (store == null) "metadata" else "content",
                "binding_id" to store?.bindingId?.toString(),
                "tables" to tables,
            ),
        )
    }

    private fun receiptSql() =
        if (store == null) {
            "SELECT o.operation_id, o.reserved_sequence, o.status AS outcome, o.receipt_json->>'metadata_epoch' AS epoch, " +
                "o.receipt_json->>'binding_id' AS binding, to_jsonb(o)::text AS body FROM public.site_operations o " +
                "WHERE o.workspace_id = ? AND o.reserved_sequence > ? AND o.reserved_sequence <= ? ORDER BY o.reserved_sequence"
        } else {
            "SELECT o.operation_id, o.reserved_sequence, o.outcome, o.committed_epoch::text AS epoch, NULL AS binding, " +
                "(to_jsonb(o) || jsonb_build_object('created_at', to_char(o.created_at AT TIME ZONE 'UTC', " +
                "'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"')))::text AS body FROM $quoted.content_operations o " +
                "WHERE o.reserved_sequence > ? AND o.reserved_sequence <= ? ORDER BY o.reserved_sequence"
        }

    private fun proves(
        row: ResultSet,
        step: WorkspaceStep,
    ): Boolean {
        val epoch = if (store == null) step.markers.metadata.epoch else step.markers.content?.epoch
        val bound =
            store != null || row.getString("binding") ==
                step.markers.metadata.store
                    ?.bindingId
                    ?.toString()
        return bound &&
            row.getObject("operation_id", UUID::class.java) == step.operation &&
            row.getLong("reserved_sequence") == sequence(step) &&
            row.getString("outcome") == step.outcome?.name &&
            row.getString("epoch") == epoch?.toString()
    }

    private fun select(
        sql: String,
        inputs: List<Any>,
        visit: (ResultSet) -> Unit,
    ) = db.prepareStatement(sql).use { query ->
        query.fetchSize = ROWS
        inputs.forEachIndexed { index, value -> query.setObject(index + 1, value) }
        query.executeQuery().use { while (it.next()) visit(it) }
    }

    private fun hold(): Nothing = throw StoreRefusal(StoreFailure.HOLD)

    companion object {
        private const val UNROTATED = 3
        private const val ROWS = 500
        private val HEX = HexFormat.of()

        /** What a pinned design serves. Its status and audit columns may change without a witnessed step. */
        private const val VERSION =
            "v.object_id, v.version, v.schema_format, v.body_json, v.body_hash, v.pins_json, v.requirements_json"

        /** The shapes a site names itself, those its exposed pages pin, and every shape that those pin in turn. */
        private const val SHAPES =
            "WITH RECURSIVE named AS (" +
                "SELECT workspace_id, shape_id AS object_id, shape_version AS version FROM public.site_editor_shapes " +
                "UNION SELECT workspace_id, shape_id, shape_version FROM public.site_exposure_grants " +
                "UNION SELECT s.workspace_id, s.id, (p.pin->>'version')::int FROM public.site_routes r " +
                "JOIN public.page_versions v " +
                "ON (v.workspace_id, v.object_id, v.version) = (r.workspace_id, r.page_id, r.exposed_version) " +
                "CROSS JOIN LATERAL jsonb_array_elements(v.pins_json) p(pin) " +
                "JOIN public.shapes s ON s.workspace_id = v.workspace_id AND s.name = p.pin->>'name' WHERE p.pin->>'family' = 'shape' " +
                "UNION SELECT s.workspace_id, s.id, (p.pin->>'version')::int FROM named n " +
                "JOIN public.shape_versions v ON v.workspace_id = n.workspace_id AND v.object_id = n.object_id AND v.version = n.version " +
                "CROSS JOIN LATERAL jsonb_array_elements(v.pins_json) p(pin) " +
                "JOIN public.shapes s ON s.workspace_id = v.workspace_id AND s.name = p.pin->>'name' WHERE p.pin->>'family' = 'shape') " +
                "SELECT $VERSION, shape.name AS shape_name FROM named n " +
                "JOIN public.shape_versions v USING (workspace_id, object_id, version) " +
                "JOIN public.shapes shape ON shape.workspace_id = v.workspace_id AND shape.id = v.object_id WHERE v.workspace_id = ?"

        /** A credential rotation is not a witnessed step, so nothing that one may change is part of the proof. */
        private val METADATA =
            listOf(
                "site_continuity" to "SELECT * FROM public.site_continuity WHERE workspace_id = ?",
                "sites" to
                    "SELECT id, workspace_id, name, enabled, revision, policies_json, branding_json, binding_id " +
                    "FROM public.sites WHERE workspace_id = ?",
                "site_origins" to "SELECT * FROM public.site_origins WHERE workspace_id = ?",
                "site_routes" to "SELECT * FROM public.site_routes WHERE workspace_id = ?",
                "site_editor_shapes" to "SELECT * FROM public.site_editor_shapes WHERE workspace_id = ?",
                "site_exposure_grants" to "SELECT * FROM public.site_exposure_grants WHERE workspace_id = ?",
                "page_versions" to
                    "SELECT $VERSION, page.name AS page_name FROM public.page_versions v JOIN public.pages page " +
                    "ON page.workspace_id = v.workspace_id AND page.id = v.object_id " +
                    "WHERE v.workspace_id = ? AND EXISTS (SELECT 1 FROM public.site_routes r " +
                    "WHERE r.workspace_id = v.workspace_id AND r.page_id = v.object_id AND r.exposed_version = v.version)",
                "shape_versions" to SHAPES,
                "site_content_stores" to
                    "SELECT binding_id, workspace_id, database_identity, schema_name, schema_level, epoch, retired_at " +
                    "FROM public.site_content_stores " +
                    "WHERE workspace_id = ?",
                "site_assets" to
                    "SELECT a.site_id, a.asset_hash, a.media_type, a.byte_count, encode(sha256(a.bytes), 'hex') AS stored " +
                    "FROM public.site_assets a JOIN public.sites s ON s.id = a.site_id WHERE s.workspace_id = ?",
                "site_release_assets" to
                    "SELECT a.* FROM public.site_release_assets a JOIN public.sites s ON s.id = a.site_id WHERE s.workspace_id = ?",
            )

        private val CONTENT =
            listOf(
                "content_store_state",
                "content_records",
                "content_record_revisions",
                "published_content_records",
                "content_create_requests",
            ).map { it to "SELECT * FROM {schema}.$it" }

        fun sequence(step: WorkspaceStep): Long = step.markers.metadata.committedSequence

        /** Counters are decimal strings in every signed document, whatever width the column has. */
        private fun plain(fields: Map<*, *>): Map<String, Any?> = fields.entries.associate { (key, value) -> key as String to plain(value) }

        private fun plain(value: Any?): Any? =
            when (value) {
                is Number -> value.toString()
                is Map<*, *> -> plain(value)
                is List<*> -> value.map(::plain)
                else -> value
            }

        /** One read-only snapshot. The session's own settings never reach the compared text. */
        fun <T> read(
            db: Connection,
            scope: ContinuityScope,
            store: StoreParticipant?,
            schema: String,
            query: (ParticipantReader) -> T,
        ): T {
            db.isReadOnly = true
            db.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            db.autoCommit = false
            try {
                db.createStatement().use { it.execute("SET LOCAL TimeZone TO 'UTC'") }
                return query(ParticipantReader(db, scope, store, schema))
            } finally {
                db.rollback()
            }
        }
    }
}
