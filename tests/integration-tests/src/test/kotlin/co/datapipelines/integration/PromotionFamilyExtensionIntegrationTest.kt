package co.datapipelines.integration

import co.datapipelines.application.promotion.StandardVersionedAdapter
import co.datapipelines.dependencies.ExtensionReleaseWrite
import co.datapipelines.dependencies.ExtensionStorageBridge
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PointerState
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.SaveOutcome
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StoredObjectSummary
import co.datapipelines.dependencies.StoredPointerState
import co.datapipelines.dependencies.StoredReleaseSummary
import co.datapipelines.dependencies.StoredVersionState
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.io.File
import java.sql.DriverManager
import java.util.ServiceLoader
import java.util.UUID
import java.util.zip.ZipFile

/**
 * #1290 P01a A4 — generic PostgreSQL & packaging integration proof for test-only extension families.
 *
 * Imports ZERO types from any test-extension module and boots ZERO new `@SpringBootTest` contexts.
 * Provisions the test extension tables via the scratch database admin/migrator role, grants only
 * DML (`SELECT, INSERT, UPDATE, DELETE`) to a least-privilege runtime login (verifying zero runtime DDL),
 * exercises [StandardVersionedAdapter] against real PostgreSQL, and asserts the test-only module is
 * absent from the built `:modules:app:bootJar`.
 */
class PromotionFamilyExtensionIntegrationTest {
    private val scratch by lazy { SharedE2e.scratchDatabase("promotion_family_ext_1290") }
    private val workspace = OwnerScope.Workspace(UUID.fromString("00000000-0000-0000-0000-000000000801"))
    private val actorId = UUID.fromString("00000000-0000-0000-0000-000000000802")

    @Test
    fun `extension family persists through StandardVersionedAdapter on PostgreSQL with DML-only runtime grants`() {
        val spis = ServiceLoader.load(PromotableExtensionTestSpi::class.java).toList()
        spis.shouldNotBeEmpty()

        for (spi in spis) {
            val spec = spi.fixtureSpec()
            val objectsTable = validateSqlIdentifier(spec.tableName)
            val versionsTable = validateSqlIdentifier(spec.versionsTableName)
            val runtimeRole = "dp_ext_rt_${UUID.randomUUID().toString().replace("-", "").take(8)}"
            val runtimePassword = "ext-rt-pass-1290"

            provisionTablesAsMigrator(objectsTable, versionsTable, runtimeRole, runtimePassword)

            DriverManager.getConnection(scratch.jdbcUrl, runtimeRole, runtimePassword).use { conn ->
                val jdbc = NamedParameterJdbcTemplate(SingleConnectionDataSource(conn, true))
                verifyRuntimeCannotExecuteDdl(jdbc)

                val bridge = PostgresExtensionStorageBridge(spi.declaration().key, jdbc, objectsTable, versionsTable)
                val family = spi.createFamily(StandardVersionedAdapter.factoryForBridge(bridge))
                exercisePostgresLifecycle(family, spec)
            }
        }
    }

    @Test
    fun `built bootJar ships product classes and excludes test-only promotion extension classes and services`() {
        val bootJarPath = System.getProperty("dp.bootJar.path")
        bootJarPath.shouldNotBeNull()
        val jarFile = File(bootJarPath)
        jarFile.isFile shouldBe true

        val entryNames =
            ZipFile(jarFile).use { zip ->
                zip
                    .entries()
                    .asSequence()
                    .map { it.name }
                    .toList()
            }
        val productClasses = entryNames.count { it.startsWith("BOOT-INF/classes/co/datapipelines/") && it.endsWith(".class") }
        val nestedProductJars = entryNames.count { it.startsWith("BOOT-INF/lib/") && it.contains("web-") }
        (productClasses + nestedProductJars) shouldBeGreaterThanOrEqual 1

        val forbidden =
            entryNames.filter { name ->
                name.contains("promotion-test-family") ||
                    name.contains("promotionfixture") ||
                    name.endsWith("META-INF/services/co.datapipelines.dependencies.PromotableExtensionTestSpi")
            }
        forbidden shouldBe emptyList()
    }

    @Suppress("UNCHECKED_CAST")
    private fun exercisePostgresLifecycle(
        family: PromotableFamily<*>,
        spec: co.datapipelines.dependencies.ExtensionFixtureSpec,
    ) {
        val typed = family as PromotableFamily<Any>
        val port = typed.storage.shouldNotBeNull()
        val ctx = SaveContext(workspace, actorId)

        // Save every fixture record (including ambiguous composite keys and v1 + v2 of the same object).
        val firstAddedByKey = linkedMapOf<LogicalObjectKey, Int>()
        for (record in spec.sampleRecords) {
            val def = typed.decode(record.payloadBytes, record.formatVersion)
            val key = typed.identity(workspace, def)
            val digest = typed.digest(def, record.formatVersion)
            digest shouldBe record.expectedBodyHash

            val added = port.saveRelease(ctx, def, digest)
            (added is SaveOutcome.Added) shouldBe true

            // First-install sets pointer; subsequent version leaves sticky pointer untouched.
            val pointerChanged = port.setPointerIfNone(workspace, key, record.version)
            val isFirstForKey = firstAddedByKey.putIfAbsent(record.key, record.version) == null
            pointerChanged shouldBe isFirstForKey

            // Unchanged replay with same digest succeeds idempotently.
            val replay = port.saveRelease(ctx, def, digest)
            (replay is SaveOutcome.Unchanged) shouldBe true

            // Drift conflict with different digest fails without mutating stored row.
            val conflict = port.saveRelease(ctx, def, "e".repeat(64))
            (conflict is SaveOutcome.Conflict) shouldBe true
        }

        // Ambiguous composite keys stay strictly separated in PostgreSQL.
        val objects = port.listStoredObjects(workspace)
        val storedKeys = objects.map { it.key.key }
        storedKeys shouldContain spec.ambiguousKeyPair.first
        storedKeys shouldContain spec.ambiguousKeyPair.second

        // Rollback/restore compatibility: older released version stays intact and decodable alongside newer version.
        for ((logicalKey, firstVersion) in firstAddedByKey) {
            val scoped = ScopedObjectKey(workspace, logicalKey)
            val summary = objects.first { it.key == scoped }
            summary.currentVersion shouldBe firstVersion
            val storedV1 = port.readReleased(workspace, scoped, firstVersion).shouldNotBeNull()
            typed.version(storedV1) shouldBe firstVersion
            val allVersions = port.listReleasedVersions(workspace, scoped)
            allVersions.map { it.version } shouldContain firstVersion
        }
    }

    private fun provisionTablesAsMigrator(
        objectsTable: String,
        versionsTable: String,
        runtimeRole: String,
        runtimePassword: String,
    ) {
        DriverManager.getConnection(scratch.jdbcUrl, scratch.username, scratch.password).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("""DROP TABLE IF EXISTS "$versionsTable" CASCADE""")
                stmt.execute("""DROP TABLE IF EXISTS "$objectsTable" CASCADE""")
                stmt.execute(
                    """
                    CREATE TABLE "$objectsTable" (
                        workspace_id UUID NOT NULL,
                        encoded_key TEXT NOT NULL,
                        name TEXT NOT NULL,
                        display_name TEXT NOT NULL,
                        current_version INT NULL,
                        PRIMARY KEY (workspace_id, encoded_key)
                    )
                    """.trimIndent(),
                )
                stmt.execute(
                    """
                    CREATE TABLE "$versionsTable" (
                        workspace_id UUID NOT NULL,
                        encoded_key TEXT NOT NULL,
                        version_number INT NOT NULL,
                        name TEXT NOT NULL,
                        display_name TEXT NOT NULL,
                        body_hash TEXT NOT NULL,
                        payload_bytes BYTEA NOT NULL,
                        released_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                        created_by UUID NOT NULL,
                        PRIMARY KEY (workspace_id, encoded_key, version_number),
                        FOREIGN KEY (workspace_id, encoded_key) REFERENCES "$objectsTable"(workspace_id, encoded_key)
                    )
                    """.trimIndent(),
                )
                stmt.execute("""CREATE ROLE "$runtimeRole" LOGIN NOINHERIT PASSWORD '$runtimePassword'""")
                stmt.execute("""REVOKE CREATE ON SCHEMA public FROM PUBLIC""")
                stmt.execute("""GRANT USAGE ON SCHEMA public TO "$runtimeRole"""")
                stmt.execute("""GRANT SELECT, INSERT, UPDATE, DELETE ON "$objectsTable", "$versionsTable" TO "$runtimeRole"""")
            }
        }
    }

    private fun verifyRuntimeCannotExecuteDdl(jdbc: NamedParameterJdbcTemplate) {
        shouldThrow<Exception> {
            jdbc.jdbcTemplate.execute("CREATE TABLE forbidden_runtime_ddl (id INT)")
        }
    }

    private fun validateSqlIdentifier(name: String): String {
        require(Regex("[a-z][a-z0-9_]{0,62}").matches(name)) { "invalid SQL table identifier: '$name'" }
        return name
    }

    private class PostgresExtensionStorageBridge(
        private val family: FamilyKey,
        private val jdbc: NamedParameterJdbcTemplate,
        private val objectsTable: String,
        private val versionsTable: String,
    ) : ExtensionStorageBridge {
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
    }
}
