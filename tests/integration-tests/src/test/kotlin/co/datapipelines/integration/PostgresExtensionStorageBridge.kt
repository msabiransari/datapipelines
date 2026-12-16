package co.datapipelines.integration

import co.datapipelines.dependencies.ExtensionReleaseWrite
import co.datapipelines.dependencies.ExtensionStorageBridge
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PointerState
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StoredObjectSummary
import co.datapipelines.dependencies.StoredPointerState
import co.datapipelines.dependencies.StoredReleaseSummary
import co.datapipelines.dependencies.StoredVersionState
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * An extension family's storage over the two tables a test provisions for it, read and written through the application's own
 * data source (#1290 P01a A4). Table names are validated identifiers; every value is bound. [inserts] and [prechecks] count
 * what the engine asked of the family.
 */
internal class PostgresExtensionStorageBridge(
    private val family: FamilyKey,
    private val jdbc: NamedParameterJdbcTemplate,
    private val objectsTable: String,
    private val versionsTable: String,
) : ExtensionStorageBridge {
    val inserts = AtomicInteger()
    val prechecks = AtomicInteger()

    init {
        listOf(objectsTable, versionsTable).forEach { table ->
            require(IDENTIFIER.matches(table)) { "invalid SQL table identifier: '$table'" }
        }
    }

    override fun precheckAbsent(
        scope: OwnerScope,
        absent: List<ScopedObjectKey>,
        actorId: UUID,
    ) {
        prechecks.incrementAndGet()
    }

    override fun listObjects(scope: OwnerScope): List<StoredObjectSummary> {
        val ws = workspaceId(scope)
        val sql =
            """
            SELECT o.encoded_key, o.name, o.display_name, o.current_version,
                   v.version_number AS newest_version, v.body_hash AS newest_hash
            FROM "$objectsTable" o
            JOIN LATERAL (
                SELECT version_number, body_hash
                FROM "$versionsTable"
                WHERE workspace_id = o.workspace_id AND encoded_key = o.encoded_key
                ORDER BY version_number DESC
                LIMIT 1
            ) v ON true
            WHERE o.workspace_id = :ws
            ORDER BY o.encoded_key ASC
            """.trimIndent()
        return jdbc
            .query(sql, MapSqlParameterSource("ws", ws)) { rs, _ ->
                val encoded = rs.getString("encoded_key")
                val logical = LogicalObjectKey.decode(encoded)
                val current = rs.getObject("current_version")?.let { (it as Number).toInt() }
                StoredObjectSummary(
                    family = family,
                    key = ScopedObjectKey(scope, logical),
                    legacyId = encoded,
                    name = rs.getString("name"),
                    displayName = rs.getString("display_name"),
                    newestVersion = rs.getInt("newest_version"),
                    newestHash = rs.getString("newest_hash"),
                    pointer = if (current != null) PointerState.RELEASE else PointerState.NONE,
                    currentVersion = current,
                )
            }.sortedBy { it.key }
    }

    override fun listReleasedVersions(
        scope: OwnerScope,
        key: ScopedObjectKey,
    ): List<StoredReleaseSummary> {
        val sql =
            """
            SELECT version_number, body_hash, name
            FROM "$versionsTable"
            WHERE workspace_id = :ws AND encoded_key = :key
            ORDER BY version_number ASC
            """.trimIndent()
        val params = MapSqlParameterSource().addValue("ws", workspaceId(scope)).addValue("key", key.key.encode())
        return jdbc.query(sql, params) { rs, _ ->
            StoredReleaseSummary(
                version = rs.getInt("version_number"),
                bodyHash = rs.getString("body_hash"),
                name = rs.getString("name"),
            )
        }
    }

    override fun readReleasedBytes(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): ByteArray? {
        val sql =
            """
            SELECT payload_bytes FROM "$versionsTable"
            WHERE workspace_id = :ws AND encoded_key = :key AND version_number = :ver
            """.trimIndent()
        val params =
            MapSqlParameterSource()
                .addValue("ws", workspaceId(scope))
                .addValue("key", key.key.encode())
                .addValue("ver", version)
        return jdbc.query(sql, params) { rs, _ -> rs.getBytes("payload_bytes") }.firstOrNull()
    }

    override fun existsByName(
        scope: OwnerScope,
        name: String,
    ): Boolean {
        val sql = """SELECT 1 FROM "$objectsTable" WHERE workspace_id = :ws AND name = :name LIMIT 1"""
        val params = MapSqlParameterSource().addValue("ws", workspaceId(scope)).addValue("name", name)
        return jdbc.query(sql, params) { _, _ -> 1 }.isNotEmpty()
    }

    override fun findStoredVersion(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): StoredVersionState? {
        val sql =
            """
            SELECT version_number, body_hash FROM "$versionsTable"
            WHERE workspace_id = :ws AND encoded_key = :key AND version_number = :ver
            """.trimIndent()
        val params =
            MapSqlParameterSource()
                .addValue("ws", workspaceId(scope))
                .addValue("key", key.key.encode())
                .addValue("ver", version)
        return jdbc
            .query(sql, params) { rs, _ ->
                StoredVersionState(released = true, bodyHash = rs.getString("body_hash"))
            }.firstOrNull()
    }

    override fun findPointer(
        scope: OwnerScope,
        key: ScopedObjectKey,
    ): StoredPointerState? {
        val sql = """SELECT current_version FROM "$objectsTable" WHERE workspace_id = :ws AND encoded_key = :key"""
        val params = MapSqlParameterSource().addValue("ws", workspaceId(scope)).addValue("key", key.key.encode())
        return jdbc
            .query(sql, params) { rs, _ ->
                val current = rs.getObject("current_version")?.let { (it as Number).toInt() }
                StoredPointerState(current)
            }.firstOrNull()
    }

    override fun resolvePinTarget(
        scope: OwnerScope,
        lookupKey: String,
    ): ScopedObjectKey? {
        val sql =
            """
            SELECT encoded_key FROM "$objectsTable"
            WHERE workspace_id = :ws AND (encoded_key = :lookup OR name = :lookup)
            LIMIT 1
            """.trimIndent()
        val params = MapSqlParameterSource().addValue("ws", workspaceId(scope)).addValue("lookup", lookupKey)
        return jdbc
            .query(sql, params) { rs, _ -> ScopedObjectKey(scope, LogicalObjectKey.decode(rs.getString("encoded_key"))) }
            .firstOrNull()
    }

    override fun insertReleased(write: ExtensionReleaseWrite): Boolean {
        inserts.incrementAndGet()
        val ws = workspaceId(write.scope)
        val encodedKey = write.key.key.encode()
        val insertedObj =
            jdbc.update(
                """
                INSERT INTO "$objectsTable" (workspace_id, encoded_key, name, display_name)
                VALUES (:ws, :key, :name, :display)
                ON CONFLICT (workspace_id, encoded_key) DO NOTHING
                """.trimIndent(),
                MapSqlParameterSource()
                    .addValue("ws", ws)
                    .addValue("key", encodedKey)
                    .addValue("name", write.name)
                    .addValue("display", write.displayName),
            )
        jdbc.update(
            """
            INSERT INTO "$versionsTable"
                (workspace_id, encoded_key, version_number, name, display_name, body_hash, payload_bytes, created_by)
            VALUES (:ws, :key, :ver, :name, :display, :hash, :payload, :actor)
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("ws", ws)
                .addValue("key", encodedKey)
                .addValue("ver", write.version)
                .addValue("name", write.name)
                .addValue("display", write.displayName)
                .addValue("hash", write.bodyHash)
                .addValue("payload", write.payloadBytes)
                .addValue("actor", write.actorId),
        )
        return insertedObj > 0
    }

    override fun setPointerIfNone(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): Boolean {
        val updated =
            jdbc.update(
                """
                UPDATE "$objectsTable"
                SET current_version = :ver
                WHERE workspace_id = :ws AND encoded_key = :key AND current_version IS NULL
                """.trimIndent(),
                MapSqlParameterSource()
                    .addValue("ws", workspaceId(scope))
                    .addValue("key", key.key.encode())
                    .addValue("ver", version),
            )
        return updated > 0
    }

    private fun workspaceId(scope: OwnerScope): UUID =
        when (scope) {
            is OwnerScope.Workspace -> scope.workspaceId
            OwnerScope.Deployment -> throw IllegalArgumentException("workspace scope required")
        }

    private companion object {
        val IDENTIFIER = Regex("[a-z][a-z0-9_]{0,62}")
    }
}
