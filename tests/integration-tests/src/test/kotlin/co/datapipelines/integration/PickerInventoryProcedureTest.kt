package co.datapipelines.integration

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException

/**
 * **The operator's pre-activation picker inventory, executed as documented (#1135 r3 F8).**
 *
 * The procedure is the `sql` block of `docs/dashboards.md` §5.7 that opens with `-- #1135 picker inventory`; this class
 * extracts it from the document (never a copy) and runs it, as one script, on a metadata database it owns — a scratch
 * database migrated by the application's shipped Flyway scripts (Flyway is driven by reflection: it is a runtime-only
 * dependency of the app module, the [PublishedMethodDowngradeBarrierIntegrationTest] precedent) and seeded with history
 * written past every validator:
 *
 * - a reserved control in a NONCURRENT released version (the current version is clean);
 * - an INDIRECT reader: a draft whose picker's own body never names the end user, but whose pinned template imports a
 *   library that binds it — and a clean set that pins the SAME library at a later version that does not;
 * - UNRESOLVED pins: a discarded version whose picker pins a template that exists only in ANOTHER workspace, and an
 *   import of a version that does not exist;
 * - a clean set: a plain picker, an import cycle (the walk must end) and a constants control.
 *
 * The report is compared whole; the metadata is byte-for-byte (and row-version) unchanged after the run; a write placed
 * inside the procedure's transaction is refused by the database; and the statement timeout is in force.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PickerInventoryProcedureTest {
    private val db = SharedE2e.scratchDatabase("picker_inventory")

    @BeforeAll
    fun migrateAndSeed() {
        migrate()
        seed()
    }

    @Test
    fun `the documented procedure reports exactly the planted findings, with object, version, field and pin path`() {
        val before = snapshot()
        val report = run(procedure())
        withClue(report.joinToString("\n")) { report shouldBe EXPECTED }
        snapshot() shouldBe before
    }

    @Test
    fun `the procedure's transaction is read-only - a write inside it is refused and nothing changes`() {
        val before = snapshot()
        val script = procedure()
        val planted = script.replace(ROLLBACK, "DELETE FROM parameter_set_versions;\n$ROLLBACK")
        withClue("the plant's anchor occurs exactly once") { Regex(Regex.escape(ROLLBACK)).findAll(script).count() shouldBe 1 }
        val refusal = runCatching { run(planted) }.exceptionOrNull()
        withClue(refusal.toString()) { (refusal as SQLException).sqlState shouldBe READ_ONLY_SQL_STATE }
        snapshot() shouldBe before
    }

    @Test
    fun `the procedure's statement timeout is in force inside its transaction`() {
        val script = procedure()
        val anchor = "SET LOCAL statement_timeout = '60s';"
        script shouldContain anchor
        val shown =
            connection().use { connection ->
                val lines = batchLines(connection, script.substringBefore(anchor) + anchor + "\nSHOW statement_timeout;")
                connection.createStatement().use { it.execute(ROLLBACK) }
                lines
            }
        shown shouldBe listOf("1min")
    }

    // ------------------------------------------------------------------------- the procedure

    /** The §5.7 block, read from the document every run. */
    private fun procedure(): String {
        val text = File(repoRoot(), "docs/dashboards.md").readText()
        val blocks = Regex("```sql\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(text).map { it.groupValues[1] }
        return blocks.filter { it.startsWith(MARKER) }.toList().single()
    }

    /** Runs [script] as one simple-protocol batch, as psql would; returns each result row as one comparable line. */
    private fun run(script: String): List<String> = connection().use { batchLines(it, script) }

    /** Every row of every result [script] produces on [connection], in order. */
    private fun batchLines(
        connection: Connection,
        script: String,
    ): List<String> =
        connection.createStatement().use { statement ->
            val lines = mutableListOf<String>()
            statement.execute(script)
            do {
                lines += statement.resultSet?.use(::rowLines).orEmpty()
            } while (statement.moreResults || statement.updateCount != -1)
            lines
        }

    private fun rowLines(rows: ResultSet): List<String> {
        val width = rows.metaData.columnCount
        return generateSequence { if (rows.next()) (1..width).joinToString(" | ") { rows.getString(it).orEmpty() } else null }.toList()
    }

    /** Every metadata row the procedure reads, with its row version: a write of any kind changes it. */
    private fun snapshot(): List<String> =
        connection().use { connection ->
            connection.createStatement().use { statement ->
                TABLES.map { table ->
                    statement
                        .executeQuery(
                            "SELECT count(*), md5(coalesce(string_agg(t::text || xmin::text, ',' ORDER BY t::text), '')) FROM $table t",
                        ).use {
                            it.next()
                            "$table ${it.getLong(1)} ${it.getString(2)}"
                        }
                }
            }
        }

    // ------------------------------------------------------------------------- the database and its history

    private fun migrate() {
        val flywayClass = Class.forName("org.flywaydb.core.Flyway")
        val configuration = flywayClass.getMethod("configure").invoke(null)
        val type = configuration.javaClass
        type
            .getMethod("dataSource", String::class.java, String::class.java, String::class.java)
            .invoke(configuration, db.jdbcUrl, db.username, db.password)
        type.getMethod("locations", Array<String>::class.java).invoke(configuration, arrayOf("classpath:db/migration"))
        val flyway = type.getMethod("load").invoke(configuration)
        try {
            flyway.javaClass.getMethod("migrate").invoke(flyway)
        } catch (failure: InvocationTargetException) {
            throw IllegalStateException(failure.targetException.message, failure)
        }
    }

    private fun seed() {
        sql(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                "('$USER_ID', 'inventory@e2e.test', 'Inventory', 'test', 'inventory-sub', TRUE, TRUE)",
        )
        sql("INSERT INTO workspaces (id, name, display_name) VALUES ('$WS_ID', '$WS', 'Inventory'), ('$OTHER_ID', '$OTHER', 'Other')")
        template(WS_ID, "inv/lib/where.sql", 1, "<#macro where>parent = :end_user_id</#macro>", library = true)
        template(WS_ID, "inv/lib/where.sql", 2, "<#macro where>1 = 1</#macro>", library = true)
        template(WS_ID, "inv/picker_indirect.sql", 1, PICKER_USING_WHERE, imports = imports("inv/lib/where.sql" to 1))
        template(WS_ID, "inv/picker_clean.sql", 1, PICKER_USING_WHERE, imports = imports("inv/lib/where.sql" to 2))
        template(WS_ID, "inv/plain.sql", 1, "SELECT 'a' AS value, 'A' AS display_value, FALSE AS is_default ORDER BY 1")
        template(WS_ID, "inv/picker_broken.sql", 1, PICKER_USING_WHERE, imports = imports("inv/lib/missing.sql" to 4))
        template(WS_ID, "inv/lib/a.sql", 1, "<#macro a>1 = 1</#macro>", library = true, imports = imports("inv/lib/b.sql" to 1))
        template(WS_ID, "inv/lib/b.sql", 1, "<#macro b>1 = 1</#macro>", library = true, imports = imports("inv/lib/a.sql" to 1))
        template(WS_ID, "inv/picker_cycle.sql", 1, PICKER_USING_WHERE, imports = imports("inv/lib/a.sql" to 1))
        // Exists only in the other workspace, where it binds the name: a pin is resolved in the set's OWN workspace.
        template(OTHER_ID, "inv/elsewhere.sql", 1, "SELECT :end_user_id AS value, 'x' AS display_value, FALSE AS is_default")

        set(SET_RESERVED, "inv/sets/reserved", current = 2)
        setVersion(SET_RESERVED, 1, "RELEASED", "[${constants("region")},$RESERVED_CONTROL]")
        setVersion(SET_RESERVED, 2, "RELEASED", "[${constants("region")}]")
        set(SET_INDIRECT, "inv/sets/indirect", current = null)
        setVersion(SET_INDIRECT, 1, "DRAFT", "[${picker("child", "inv/picker_indirect.sql")}]")
        set(SET_UNRESOLVED, "inv/sets/unresolved", current = null)
        setVersion(
            SET_UNRESOLVED,
            1,
            "DISCARDED",
            "[${picker("away", "inv/elsewhere.sql")},${picker("broken", "inv/picker_broken.sql")}]",
        )
        set(SET_CLEAN, "inv/sets/clean", current = 1)
        setVersion(
            SET_CLEAN,
            1,
            "RELEASED",
            "[${picker("plain", "inv/plain.sql")},${picker("later", "inv/picker_clean.sql")}," +
                "${picker("cycle", "inv/picker_cycle.sql")},${constants("mode")}]",
        )
    }

    private fun template(
        workspace: String,
        name: String,
        version: Int,
        body: String,
        library: Boolean = false,
        imports: String = "[]",
    ) {
        sql(
            "INSERT INTO templates (id, name, display_name, description, current_version, workspace_id, created_by) " +
                "VALUES (gen_random_uuid(), '$name', '$name', '', 1, '$workspace', '$USER_ID') ON CONFLICT (workspace_id, name) DO NOTHING",
        )
        sql(
            "INSERT INTO template_versions (template_id, version, engine, dialect, is_library, imports_json, body, body_hash, status, " +
                "created_by, released_by, released_at) SELECT id, $version, 'freemarker', 'POSTGRES', $library, '$imports'::jsonb, " +
                "'${body.replace("'", "''")}', 'seed-$name-$version', 'RELEASED', '$USER_ID', '$USER_ID', NOW() " +
                "FROM templates WHERE workspace_id = '$workspace' AND name = '$name'",
        )
    }

    private fun set(
        id: String,
        name: String,
        current: Int?,
    ) = sql(
        "INSERT INTO parameter_sets (id, workspace_id, name, display_name, current_version, created_by) " +
            "VALUES ('$id', '$WS_ID', '$name', 'Inventory', ${current ?: "NULL"}, '$USER_ID')",
    )

    private fun setVersion(
        id: String,
        version: Int,
        status: String,
        parameters: String,
    ) {
        val released = if (status == "DRAFT") "NULL, NULL" else "NOW(), '$USER_ID'"
        val discarded = if (status == "DISCARDED") "NOW(), '$USER_ID'" else "NULL, NULL"
        sql(
            "INSERT INTO parameter_set_versions (parameter_set_id, version, body_json, status, body_hash, created_by, " +
                "released_at, released_by, discarded_at, discarded_by) VALUES ('$id', $version, " +
                "'{\"display_name\":\"Inventory\",\"parameters\":$parameters}'::jsonb, '$status', 'seed-$id-$version', '$USER_ID', " +
                "$released, $discarded)",
        )
    }

    private fun imports(vararg pins: Pair<String, Int>): String =
        pins.joinToString(",", "[", "]") { (id, version) -> """{"id":"$id","version":$version,"alias":"w"}""" }

    private fun picker(
        name: String,
        template: String,
    ): String =
        """{"name":"$name","label":"L","type":"STRING","kind":"SELECT","cardinality":"SINGLE",""" +
            """"source":{"template":{"id":"$template","version":1},"datasource":"inv-src"}}"""

    private fun constants(name: String): String =
        """{"name":"$name","label":"L","type":"STRING","kind":"SELECT","cardinality":"SINGLE",""" +
            """"source":{"constants":[{"value":"a","display_value":"A","is_default":true}]}}"""

    private fun sql(statement: String) = connection().use { connection -> connection.createStatement().use { it.execute(statement) } }

    private fun connection() = DriverManager.getConnection(db.jdbcUrl, db.username, db.password)

    private fun repoRoot(): File =
        requireNotNull(
            generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
                .firstOrNull { File(it, "settings.gradle.kts").exists() },
        ) { "no settings.gradle.kts above ${System.getProperty("user.dir")}" }

    private companion object {
        const val MARKER = "-- #1135 picker inventory"
        const val ROLLBACK = "ROLLBACK;"
        const val READ_ONLY_SQL_STATE = "25006"
        val TABLES = listOf("parameter_sets", "parameter_set_versions", "templates", "template_versions", "workspaces")

        const val USER_ID = "e1358000-0000-0000-0000-000000000001"
        const val WS = "inventory"
        const val WS_ID = "e1358100-0000-0000-0000-000000000001"
        const val OTHER = "inventory_other"
        const val OTHER_ID = "e1358100-0000-0000-0000-000000000002"
        const val SET_RESERVED = "e1358200-0000-0000-0000-000000000001"
        const val SET_INDIRECT = "e1358200-0000-0000-0000-000000000002"
        const val SET_UNRESOLVED = "e1358200-0000-0000-0000-000000000003"
        const val SET_CLEAN = "e1358200-0000-0000-0000-000000000004"

        const val PICKER_USING_WHERE = "SELECT id AS value, id AS display_value, FALSE AS is_default FROM kids WHERE <@w.where/> ORDER BY 1"
        const val RESERVED_CONTROL = """{"name":"end_user_id","label":"Old","type":"STRING","kind":"INPUT","cardinality":"SINGLE"}"""

        /** workspace | set | version | status | current | field | pin path | kind — in the procedure's own order. */
        val EXPECTED =
            listOf(
                "inventory | inv/sets/indirect | 1 | DRAFT | f | parameters[0].source.template | " +
                    "inv/picker_indirect.sql@1 > inv/lib/where.sql@1 | names_end_user",
                "inventory | inv/sets/reserved | 1 | RELEASED | f | parameters[1].name |  | reserved_control",
                "inventory | inv/sets/unresolved | 1 | DISCARDED | f | parameters[0].source.template | " +
                    "inv/elsewhere.sql@1 | unresolved_pin",
                "inventory | inv/sets/unresolved | 1 | DISCARDED | f | parameters[1].source.template | " +
                    "inv/picker_broken.sql@1 > inv/lib/missing.sql@4 | unresolved_pin",
            )
    }
}
