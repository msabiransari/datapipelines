package co.datapipelines.integration

import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.DemoWorkspaceSeeder
import co.datapipelines.auth.UserService
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.pages.MetadataMarker
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.WorkspaceReceipt
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.zip.CRC32

/**
 * The rehearsal of V84 (#1431) over a populated V83 installation: the shipped `demo` workspace with the shipped sample
 * content, a member that never wrote and a member that settled two operations, all witnessed in one [RehearsalWitness].
 * Each [clone] is a database of its own.
 */
internal class FirstUseMigrationRig : AutoCloseable {
    private val directory = Files.createTempDirectory("v84-rehearsal").toRealPath()
    val witness = RehearsalWitness(directory)
    val actor: UUID = UUID.randomUUID()
    val demo: UUID = DemoWorkspaceSeeder.DEMO_WORKSPACE_ID
    val joined: UUID = UUID.randomUUID()
    private val source = SharedE2e.scratchDatabase(SOURCE)

    /** The V83 data as it was before any clone: a count and a digest of every seeded table. */
    val baseline: Map<String, String>

    init {
        MetadataLogins.provision(source.jdbcUrl, source.username, source.password)
        val database = Database(source)
        database.migrate("83")
        SharedE2e.insertHumanUser(
            jdbc = database.runtime,
            id = actor,
            email = "rehearsal@example.test",
            displayName = "Rehearsal",
            provider = "test",
            providerSubject = "rehearsal",
            isActive = true,
            isAdmin = false,
        )
        seedDemo(database.runtime)
        database.runtime.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, 'joined', 'Joined')", joined) shouldBe 1
        listOf(joined, demo).forEach { join(database.runtime, it) }
        (1L..SETTLED).forEach { settle(database.runtime, demo, it) }
        baseline = database.evidence()
    }

    /** Runs [work] on a copy of the V83 installation and drops the copy whatever happens. */
    fun clone(
        name: String,
        work: (Database) -> Unit,
    ) {
        val copy = "scratch_${SOURCE}_$name"
        val administrator = JdbcTemplate(DriverManagerDataSource(source.jdbcUrl.sibling("postgres"), source.username, source.password))
        administrator.execute("""DROP DATABASE IF EXISTS "$copy" WITH (FORCE)""")
        administrator.execute("""CREATE DATABASE "$copy" OWNER "${MetadataLogins.MIGRATOR}" TEMPLATE "scratch_$SOURCE"""")
        try {
            work(Database(source.copy(jdbcUrl = source.jdbcUrl.sibling(copy))))
        } finally {
            administrator.execute("""DROP DATABASE IF EXISTS "$copy" WITH (FORCE)""")
        }
    }

    override fun close() {
        val administrator = JdbcTemplate(DriverManagerDataSource(source.jdbcUrl.sibling("postgres"), source.username, source.password))
        administrator.execute("""DROP DATABASE IF EXISTS "scratch_$SOURCE" WITH (FORCE)""")
        directory.toFile().deleteRecursively()
    }

    fun workspace(
        database: Database,
        name: String,
    ): UUID =
        UUID.randomUUID().also {
            database.runtime.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Before')", it, name) shouldBe 1
        }

    /** A marker row of [workspace] with the V84 columns, as the runtime login writes it. */
    fun marker(
        database: Database,
        workspace: UUID,
        sequence: Long,
        fence: Long?,
        operation: UUID?,
    ): Int =
        database.runtime.update(
            "INSERT INTO site_continuity(workspace_id, installation_id, committed_sequence, metadata_epoch, first_use_fence, " +
                "first_use_operation_id) VALUES (?, ?, ?, 0, ?, ?)",
            workspace,
            witness.scope(workspace).installationId,
            sequence,
            fence,
            operation,
        )

    private fun String.sibling(database: String) = substringBeforeLast('/') + "/" + database

    /** The shipped seeder creates `demo`; its content is the shipped examples file, stored as released versions. */
    private fun seedDemo(runtime: JdbcTemplate) {
        val named = NamedParameterJdbcTemplate(runtime)
        val users = mockk<UserService> { every { systemActor() } returns mockk { every { id } returns actor } }
        val seeder =
            DemoWorkspaceSeeder(WorkspaceRepository(named), AuditLogger(named, ObjectMapper()), users, { workspace, author ->
                val examples = ObjectMapper().readTree(repoFile("scripts/sample-data/content/examples.json"))
                examples["templates"].forEach { template(runtime, workspace, author, it) }
                examples["pipelines"].forEach { pipeline(runtime, workspace, author, it) }
            })
        seeder.ensureDemoWorkspace()?.id shouldBe demo
    }

    private fun pipeline(
        runtime: JdbcTemplate,
        workspace: UUID,
        author: UUID,
        body: JsonNode,
    ) {
        val id = UUID.randomUUID()
        val name = body["name"].asText()
        runtime.update(
            "INSERT INTO pipelines(id, name, display_name, owner_id, workspace_id) VALUES (?, ?, ?, ?, ?)",
            id,
            name,
            body["display_name"].asText(),
            author,
            workspace,
        )
        runtime.update(
            "INSERT INTO pipeline_versions(pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at) " +
                "VALUES (?, 1, ?::jsonb, ?, 'RELEASED', ?, ?, NOW())",
            id,
            body.toString(),
            sha256(body.toString().toByteArray()),
            author,
            author,
        )
        runtime.update("UPDATE pipelines SET current_version = 1 WHERE id = ?", id)
    }

    private fun template(
        runtime: JdbcTemplate,
        workspace: UUID,
        author: UUID,
        body: JsonNode,
    ) {
        val id = UUID.randomUUID()
        runtime.update(
            "INSERT INTO templates(id, name, display_name, description, workspace_id, created_by) VALUES (?, ?, ?, ?, ?, ?)",
            id,
            body["id"].asText(),
            body["display_name"].asText(),
            body["description"].asText(),
            workspace,
            author,
        )
        runtime.update(
            "INSERT INTO template_versions(template_id, version, engine, dialect, is_library, imports_json, body, body_hash, status, " +
                "created_by, released_by, released_at) VALUES (?, 1, ?, ?, ?, ?::jsonb, ?, ?, 'RELEASED', ?, ?, NOW())",
            id,
            body["engine"].asText(),
            body["dialect"]?.asText(),
            body["is_library"].asBoolean(),
            body["imports"].toString(),
            body["body"].asText(),
            sha256(body["body"].asText().toByteArray()),
            author,
            author,
        )
        runtime.update("UPDATE templates SET current_version = 1 WHERE id = ?", id)
    }

    /** What a V83 join leaves: a witnessed membership and a marker at zero, written with the columns V83 has. */
    private fun join(
        runtime: JdbcTemplate,
        workspace: UUID,
    ) {
        witness.authority.join(witness.prefix(workspace))
        runtime.update(
            "INSERT INTO site_continuity(workspace_id, installation_id, committed_sequence, metadata_epoch) VALUES (?, ?, 0, 0)",
            workspace,
            witness.scope(workspace).installationId,
        ) shouldBe 1
    }

    /** One committed operation as V83 leaves it: reserved, receipted, its marker advanced, settled. */
    private fun settle(
        runtime: JdbcTemplate,
        workspace: UUID,
        sequence: Long,
    ) {
        val operation = UUID.randomUUID()
        val markers = ParticipantMarkers(MetadataMarker(witness.scope(workspace), sequence, 0, null), null)
        witness.authority.reserve(witness.prefix(workspace), operation, markers)
        runtime.update(
            "INSERT INTO site_operations(workspace_id, operation_id, reserved_sequence, status, receipt_json) VALUES (?, ?, ?, " +
                "'COMMITTED', jsonb_build_object('writer', 1, 'installation_id', ?::uuid, 'metadata_epoch', 0, " +
                "'binding_id', NULL::uuid, 'binding_generation', NULL::bigint))",
            workspace,
            operation,
            sequence,
            witness.scope(workspace).installationId,
        ) shouldBe 1
        runtime.update("UPDATE site_continuity SET committed_sequence = ? WHERE workspace_id = ?", sequence, workspace) shouldBe 1
        val receipt = WorkspaceReceipt(operation, markers.metadata, OperationOutcome.COMMITTED)
        witness.authority.settle(witness.prefix(workspace), receipt, markers)
    }

    /** One database of the rehearsal as each login sees it. */
    class Database(
        private val ref: SharedE2e.SharedPostgresRef,
    ) {
        val runtime = JdbcTemplate(login(MetadataLogins.RUNTIME))
        val migrator = JdbcTemplate(login(MetadataLogins.MIGRATOR))

        private fun login(name: String) = DriverManagerDataSource(ref.jdbcUrl, name, ref.password)

        /** Flyway to [target] as the migration login, by reflection: this module compiles without Flyway. */
        fun migrate(target: String) {
            val configuration = Class.forName("org.flywaydb.core.Flyway").getMethod("configure").invoke(null)
            val type = configuration.javaClass
            val text = String::class.java
            type
                .getMethod("dataSource", text, text, text)
                .invoke(configuration, ref.jdbcUrl, MetadataLogins.MIGRATOR, ref.password)
            type.getMethod("locations", Array<String>::class.java).invoke(configuration, arrayOf("classpath:db/migration"))
            type.getMethod("placeholders", Map::class.java).invoke(configuration, mapOf("runtimeRole" to MetadataLogins.RUNTIME))
            type.getMethod("target", text).invoke(configuration, target)
            val flyway = type.getMethod("load").invoke(configuration)
            flyway.javaClass.getMethod("migrate").invoke(flyway)
        }

        /** The documented block exactly as printed, on a connection of its own as the operator runs it. */
        fun rollback() {
            login(MetadataLogins.MIGRATOR).connection.use { connection -> connection.createStatement().use { it.execute(documented()) } }
        }

        /** Count and digest of every seeded table, over the columns V83 has. */
        fun evidence(): Map<String, String> =
            EVIDENCE.mapValues { (_, rows) ->
                checkNotNull(
                    migrator.queryForObject(
                        "SELECT count(*) || ':' || md5(coalesce(string_agg(r.line, E'\\n' ORDER BY r.line), '')) FROM ($rows) r",
                        String::class.java,
                    ),
                )
            }

        /** The complete migration history, the marker table's shape and its rows: a refused block changes none of it. */
        fun state(): List<String> =
            STATE.flatMap { migrator.queryForList(it, String::class.java).requireNoNulls() } +
                evidence().map { (table, digest) -> "$table=$digest" }

        fun history(): List<String> =
            migrator
                .queryForList(
                    "SELECT version || '|' || script || '|' || type || '|' || checksum || '|' || success " +
                        "FROM flyway_schema_history WHERE version = '84'",
                    String::class.java,
                ).requireNoNulls()

        fun firstUseColumns(): Int =
            checkNotNull(
                migrator.queryForObject(
                    "SELECT count(*) FROM information_schema.columns " +
                        "WHERE table_name = 'site_continuity' AND column_name LIKE 'first_use%'",
                    Int::class.java,
                ),
            )
    }

    companion object {
        private const val SOURCE = "v84_rehearsal"
        private const val SETTLED = 2L
        private const val ROLLBACK_START = "<!-- v84-rollback:start -->"
        private const val ROLLBACK_END = "<!-- v84-rollback:end -->"

        private val EVIDENCE =
            mapOf(
                "workspaces" to "SELECT to_jsonb(w)::text AS line FROM workspaces w WHERE name IN ('demo', 'joined')",
                "pipelines" to
                    "SELECT to_jsonb(p)::text || to_jsonb(v)::text AS line FROM pipelines p " +
                    "JOIN pipeline_versions v ON v.pipeline_id = p.id",
                "templates" to
                    "SELECT to_jsonb(t)::text || to_jsonb(v)::text AS line FROM templates t " +
                    "JOIN template_versions v ON v.template_id = t.id",
                "site_continuity" to
                    "SELECT ROW(workspace_id, installation_id, committed_sequence, metadata_epoch, binding_id, binding_generation)::text " +
                    "AS line FROM site_continuity",
                "site_operations" to "SELECT to_jsonb(o)::text AS line FROM site_operations o",
            )

        private val STATE =
            listOf(
                "SELECT to_jsonb(h)::text FROM flyway_schema_history h ORDER BY installed_rank",
                "SELECT column_name || ' ' || data_type FROM information_schema.columns WHERE table_name = 'site_continuity' ORDER BY 1",
                "SELECT conname || ' ' || pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = 'site_continuity'::regclass " +
                    "ORDER BY 1",
                "SELECT to_jsonb(m)::text FROM site_continuity m ORDER BY workspace_id",
            )

        /** The one rollback text: the fenced block between the document's two markers. */
        fun documented(): String {
            val doc = repoFile("docs/metadata-db.md").readText()
            listOf(ROLLBACK_START, ROLLBACK_END).forEach { doc.split(it).size shouldBe 2 }
            val block = doc.substringAfter(ROLLBACK_START).substringBefore(ROLLBACK_END)
            return block.lineSequence().filterNot { it.trim().startsWith("```") }.joinToString("\n")
        }

        /** Flyway's checksum of a script, computed from its bytes alone: the CRC32 of its lines without their terminators. */
        fun checksum(script: String): Int {
            val crc = CRC32()
            repoFile("modules/app/src/main/resources/db/migration/$script")
                .readBytes()
                .toString(Charsets.UTF_8)
                .removePrefix("\uFEFF")
                .lineSequence()
                .forEach { crc.update(it.toByteArray(Charsets.UTF_8)) }
            return crc.value.toInt()
        }

        fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        private fun repoFile(path: String): File =
            generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, path) }.first { it.isFile }
    }
}
