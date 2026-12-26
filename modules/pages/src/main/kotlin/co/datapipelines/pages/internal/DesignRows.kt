package co.datapipelines.pages.internal

import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignFormat
import co.datapipelines.pages.DesignHead
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.DesignVersion
import co.datapipelines.pages.FieldRequirement
import co.datapipelines.pages.RequirementKind
import co.datapipelines.typesystem.body.StructuredBody
import co.datapipelines.typesystem.body.StructuredBodyDecoder
import co.datapipelines.typesystem.body.StructuredBodyDecoding
import co.datapipelines.typesystem.body.StructuredBodyLimits
import java.security.MessageDigest
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

/** Identifiers for SQL come only from the closed design kind, never from a design name or a wire key. */
internal enum class DesignTables(
    val heads: String,
    val versions: String,
) {
    PAGES("pages", "page_versions"),
    SHAPES("shapes", "shape_versions"),
    ;

    companion object {
        fun of(kind: DesignKind): DesignTables =
            when (kind) {
                DesignKind.PAGE -> PAGES
                DesignKind.SHAPE -> SHAPES
            }
    }
}

/** SQL on one borrowed, caller-owned metadata transaction. */
internal class DesignRows(
    private val db: Connection,
    val address: DesignAddress,
) {
    val tables = DesignTables.of(address.kind)
    private val scope = listOf(address.workspaceId, address.id)

    fun <T> query(
        sql: String,
        args: List<Any?>,
        read: (ResultSet) -> T,
    ): T? =
        db.prepareStatement(sql).use { statement ->
            args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { if (it.next()) read(it) else null }
        }

    fun execute(
        sql: String,
        args: List<Any?>,
    ): Int =
        db.prepareStatement(sql).use { statement ->
            args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }

    fun head(): DesignHead? =
        query(
            "SELECT name, revision, current_version FROM ${tables.heads} WHERE workspace_id = ? AND id = ? FOR UPDATE",
            scope,
            read = ::headOf,
        )

    fun headOf(row: ResultSet) =
        DesignHead(address, row.getString("name"), row.getLong("revision"), row.getInt("current_version").takeUnless { row.wasNull() })

    fun activeWorkspace(): Boolean =
        query(
            "SELECT id FROM workspaces WHERE id = ? AND NOT is_deleted AND deactivated_at IS NULL FOR NO KEY UPDATE",
            listOf(address.workspaceId),
        ) { true } == true

    fun version(number: Int): DesignVersion? =
        query(
            """
            SELECT h.name, h.revision, h.current_version, v.version, v.status, v.schema_format, v.body_hash,
                   v.body_json, v.pins_json, v.requirements_json
              FROM ${tables.heads} h JOIN ${tables.versions} v ON h.workspace_id = v.workspace_id AND h.id = v.object_id
             WHERE h.workspace_id = ? AND h.id = ? AND v.version = ?
            """.trimIndent(),
            scope + number,
        ) { row -> DesignStorage.decode(headOf(row), row) }

    fun draft(): Int? =
        query(
            "SELECT version FROM ${tables.versions} WHERE workspace_id = ? AND object_id = ? AND status = 'DRAFT'",
            scope,
        ) { it.getInt(1) }

    fun fallback(excluding: Int): Int? =
        query(
            """
            SELECT max(version) FROM ${tables.versions}
             WHERE workspace_id = ? AND object_id = ? AND version <> ? AND status = 'RELEASED'
            """.trimIndent(),
            scope + excluding,
        ) { row -> row.getInt(1).takeUnless { row.wasNull() } }

    fun create(name: String) {
        execute(
            "INSERT INTO ${tables.heads} (workspace_id, id, name) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
            scope + name,
        )
    }

    fun append(
        candidate: CompileResult.Compiled,
        actor: UUID,
    ): Int {
        val number =
            query(
                "UPDATE ${tables.heads} SET next_version = next_version + 1 WHERE workspace_id = ? AND id = ? RETURNING next_version - 1",
                scope,
            ) { it.getInt(1) }
        val version = requireNotNull(number) { "Missing locked design" }
        execute(
            """
            INSERT INTO ${tables.versions}
                (workspace_id, object_id, version, status, schema_format, body_json, body_hash, pins_json, requirements_json, created_by)
            VALUES (?, ?, ?, 'DRAFT', ?, ?::jsonb, ?, ?::jsonb, ?::jsonb, ?)
            """.trimIndent(),
            scope + version + DesignStorage.content(candidate) + actor,
        )
        return version
    }

    /** A peer supplies its exact number. Reserve the gap so a later local draft cannot reuse it. */
    fun insertRelease(
        version: Int,
        candidate: CompileResult.Compiled,
        actor: UUID,
    ) {
        execute(
            """
            INSERT INTO ${tables.versions}
                (workspace_id, object_id, version, status, schema_format, body_json, body_hash, pins_json, requirements_json,
                 created_by, released_by, released_at)
            VALUES (?, ?, ?, 'RELEASED', ?, ?::jsonb, ?, ?::jsonb, ?::jsonb, ?, ?, now())
            """.trimIndent(),
            scope + version + DesignStorage.content(candidate) + actor + actor,
        )
        execute(
            "UPDATE ${tables.heads} SET next_version = greatest(next_version, ?) WHERE workspace_id = ? AND id = ?",
            listOf(version + 1) + scope,
        )
    }

    fun updateDraft(
        number: Int,
        candidate: CompileResult.Compiled,
        actor: UUID,
    ) {
        val changed =
            execute(
                """
                UPDATE ${tables.versions} SET schema_format = ?, body_json = ?::jsonb, body_hash = ?,
                       pins_json = ?::jsonb, requirements_json = ?::jsonb, updated_by = ?, updated_at = now()
                 WHERE workspace_id = ? AND object_id = ? AND version = ? AND status = 'DRAFT'
                """.trimIndent(),
                DesignStorage.content(candidate) + actor + scope + number,
            )
        check(changed == 1) { "The locked draft disappeared" }
    }

    fun advance(selection: Int?): DesignHead =
        checkNotNull(
            query(
                """
                UPDATE ${tables.heads} SET current_version = ?, revision = revision + 1
                 WHERE workspace_id = ? AND id = ? RETURNING name, revision, current_version
                """.trimIndent(),
                listOf(selection) + scope,
                read = ::headOf,
            ),
        ) { "The locked design disappeared" }
}

/** Re-canonicalize PostgreSQL's jsonb text and verify the fingerprint before handing a body to a caller. */
internal object DesignStorage {
    private val decoder = StructuredBodyDecoder(StructuredBodyLimits(maxBytes = 8_388_608L))

    fun content(candidate: CompileResult.Compiled): List<Any> {
        val design = candidate.design
        return listOf(
            DesignFormat.of(design),
            design.canonical.decodeToString(),
            design.digest,
            pins(candidate.pins),
            requirements(candidate.requirements),
        )
    }

    private fun pins(pins: List<DesignPin>) =
        StructuredBody
            .ArrayRoot(
                pins.map {
                    mapOf(
                        "family" to it.family,
                        "name" to it.name,
                        "version" to it.version,
                        "released" to it.released,
                        "digest" to it.digest,
                    )
                },
            ).canonical()
            .orEmpty()

    private fun requirements(needs: List<FieldRequirement>) =
        StructuredBody
            .ArrayRoot(
                needs.map { mapOf("path" to it.path, "kind" to it.kind.name, "setting" to it.setting) },
            ).canonical()
            .orEmpty()

    private fun json(
        row: ResultSet,
        column: String,
    ): StructuredBody {
        val result = decoder.decode(row.getBytes(column))
        check(result is StructuredBodyDecoding.Decoded) { "Invalid stored design column $column" }
        return result.body
    }

    fun decode(
        head: DesignHead,
        row: ResultSet,
    ): DesignVersion {
        val root = json(row, "body_json") as StructuredBody.ObjectRoot
        val bytes = checkNotNull(root.canonical()).toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        check(row.getString("body_hash") == digest) { "Stored design digest mismatch" }
        val pins = (json(row, "pins_json") as StructuredBody.ArrayRoot).items.map(::pin)
        val requirements =
            (json(row, "requirements_json") as StructuredBody.ArrayRoot).items.map {
                FieldRequirement(
                    it.getValue("path") as String,
                    RequirementKind.valueOf(it.getValue("kind") as String),
                    it.getValue("setting") as String,
                )
            }
        return DesignVersion(
            head,
            row.getInt("version"),
            DesignStatus.valueOf(row.getString("status")),
            row.getInt("schema_format"),
            digest,
            bytes,
            pins,
            requirements,
        )
    }

    private fun pin(value: Map<String, Any?>) =
        DesignPin(
            value.getValue("family") as String,
            value.getValue("name") as String,
            Math.toIntExact(value.getValue("version") as Long),
            value.getValue("released") as Boolean,
            value.getValue("digest") as String,
        )
}
