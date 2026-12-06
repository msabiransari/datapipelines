package co.datapipelines.integration

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.images.builder.Transferable
import java.lang.reflect.InvocationTargetException
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException

/**
 * **The operator's pre-activation picker inventory, executed as documented (#1135 r3 F8, r4 F8).**
 *
 * The procedure is the `sql` block of `docs/dashboards.md` §5.7 that opens with `-- #1135 picker inventory`; this class
 * extracts it from the copy the application jar packages (the web module's processResources copies the document
 * verbatim to `docs/dashboards.md`; never a copy kept here) and runs it with the documented client and flags —
 * `psql -X -A -F '|' -v ON_ERROR_STOP=1 -f`, inside the database container — on metadata databases it owns: scratch
 * databases migrated by the application's shipped Flyway scripts (Flyway is driven by reflection: it is a runtime-only
 * dependency of the app module, the [PublishedMethodDowngradeBarrierIntegrationTest] precedent) and seeded with history
 * written past every validator.
 *
 * The planted history (r4): a reserved control in a NONCURRENT version; an INDIRECT reader (a picker importing a
 * library that binds the name); a FRAGMENTED reader (a body that assembles the bind from pieces no text search finds);
 * unresolved pins (another workspace's template, a missing import version); a non-library import; a malformed import; an
 * import cycle; an import chain past the product's ten levels; and a CLEAN set — plain pickers, a constants control and
 * an exact-version pin whose other version binds the name. Every finding is compared whole, with object, version, field
 * and pin path; the clean set yields none.
 *
 * A clean-only history yields a complete report with zero findings. A run that fails (a database without the schema)
 * or times out (a table held under an exclusive lock, the timeout lowered for the test) exits non-zero and prints no
 * `inventory_complete` row, so it cannot clear activation. The metadata is unchanged by every run; a write placed inside
 * the procedure's transaction is refused by the database; the documented statement timeout is in force.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PickerInventoryProcedureTest {
    private val db = SharedE2e.scratchDatabase("picker_inventory")
    private val clean = SharedE2e.scratchDatabase("picker_inventory_clean")
    private val empty = SharedE2e.scratchDatabase("picker_inventory_empty")

    /** The database the seeding helpers write to. */
    private var seeding = db

    @BeforeAll
    fun migrateAndSeed() {
        migrate(db)
        seed()
        migrate(clean)
        seeding = clean
        seedPeople()
        seedClean()
        seeding = db
    }

    @Test
    fun `the documented procedure reports exactly the planted findings, with object, version, field and pin path`() {
        val before = snapshot()
        val run = psql(db, procedure())
        withClue(run.toString()) {
            run.exit shouldBe 0
            run.completion shouldBe
                "$VERSIONS_SEEDED set versions, $CONTROLS_SEEDED controls, $WALKED pins and imports, ${EXPECTED.size} findings"
            run.findings shouldBe EXPECTED
        }
        snapshot() shouldBe before
    }

    @Test
    fun `a clean-only history is a complete report with zero findings`() {
        val run = psql(clean, procedure())
        withClue(run.toString()) {
            run.exit shouldBe 0
            run.findings shouldBe emptyList()
            run.completion shouldBe "2 set versions, 3 controls, 2 pins and imports, 0 findings"
        }
    }

    @Test
    fun `a failed run exits non-zero with no completion row - it cannot clear activation`() {
        val run = psql(empty, procedure())
        withClue(run.toString()) {
            (run.exit != 0) shouldBe true
            run.completion shouldBe null
            run.findings shouldBe emptyList()
            run.errors shouldContain "does not exist"
        }
    }

    @Test
    fun `a timed-out run exits non-zero with no completion row - it cannot clear activation`() {
        val script = procedure()
        withClue("the timeout anchor occurs exactly once") { Regex(Regex.escape(TIMEOUT_ANCHOR)).findAll(script).count() shouldBe 1 }
        val lowered = script.replace(TIMEOUT_ANCHOR, "SET LOCAL statement_timeout = '2s';")
        val holder = connection(db)
        val run =
            try {
                holder.autoCommit = false
                holder.createStatement().use { it.execute("LOCK TABLE parameter_set_versions IN ACCESS EXCLUSIVE MODE") }
                psql(db, lowered)
            } finally {
                holder.rollback()
                holder.close()
            }
        withClue(run.toString()) {
            (run.exit != 0) shouldBe true
            run.errors shouldContain "canceling statement due to statement timeout"
            run.completion shouldBe null
            run.findings shouldBe emptyList()
        }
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
        val anchor = TIMEOUT_ANCHOR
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

    /** The §5.7 block, read every run from the document the application jar ships (`classpath:docs/dashboards.md`). */
    private fun procedure(): String {
        val text = requireNotNull(javaClass.classLoader.getResource(PACKAGED_DOC)) { "$PACKAGED_DOC is not on the classpath" }.readText()
        val blocks = Regex("```sql\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(text).map { it.groupValues[1] }
        return blocks.filter { it.startsWith(MARKER) }.toList().single()
    }

    /** One documented `psql` run: its exit status, its finding rows, its completion row's field, and its error output. */
    private data class PsqlRun(
        val exit: Int,
        val findings: List<String>,
        val completion: String?,
        val errors: String,
    )

    /**
     * Runs [script] on [database] exactly as the document says — `psql -X -A -F '|' -v ON_ERROR_STOP=1 -f <file>` — inside
     * the database container, and reads the report the way the operator must: the exit status and the last row first.
     */
    private fun psql(
        database: SharedE2e.SharedPostgresRef,
        script: String,
    ): PsqlRun {
        val container = SharedE2e.postgres
        val file = "/tmp/picker-inventory-${System.nanoTime()}.sql"
        container.copyFileToContainer(Transferable.of(script), file)
        val name = database.jdbcUrl.substringAfterLast('/').substringBefore('?')
        val target = "postgresql://${database.username}:${database.password}@localhost:5432/$name"
        val result = container.execInContainer("psql", "-X", "-A", "-F", "|", "-v", "ON_ERROR_STOP=1", "-f", file, target)
        val rows = result.stdout.lines().filter { '|' in it && !it.startsWith(HEADER) }
        val last = rows.lastOrNull()?.split('|').orEmpty()
        val complete = last.lastOrNull() == COMPLETE
        return PsqlRun(
            exit = result.exitCode,
            findings = (if (complete) rows.dropLast(1) else rows).map { it.replace("|", " | ") },
            completion = if (complete) last[COMPLETION_FIELD] else null,
            errors = result.stderr,
        )
    }

    /** Runs [script] as one simple-protocol batch; returns each result row as one comparable line. */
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

    private fun migrate(db: SharedE2e.SharedPostgresRef) {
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

    private fun seedPeople() {
        sql(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                "('$USER_ID', 'inventory@e2e.test', 'Inventory', 'test', 'inventory-sub', TRUE, TRUE)",
        )
        sql("INSERT INTO workspaces (id, name, display_name) VALUES ('$WS_ID', '$WS', 'Inventory'), ('$OTHER_ID', '$OTHER', 'Other')")
    }

    private fun seed() {
        seedPeople()
        template(WS_ID, "inv/lib/where.sql", 1, "<#macro where>parent = :end_user_id</#macro>", library = true)
        template(WS_ID, "inv/picker_indirect.sql", 1, PICKER_USING_WHERE, imports = imports("inv/lib/where.sql" to 1))
        template(WS_ID, "inv/picker_fragment.sql", 1, FRAGMENTED_READER)
        template(WS_ID, "inv/picker_broken.sql", 1, PICKER_USING_WHERE, imports = imports("inv/lib/missing.sql" to 4))
        template(WS_ID, "inv/plain_lib.sql", 1, "-- not a library")
        template(WS_ID, "inv/picker_ineligible.sql", 1, "SELECT 1 AS value", imports = imports("inv/plain_lib.sql" to 1))
        template(WS_ID, "inv/picker_malformed.sql", 1, "SELECT 1 AS value", imports = """[{"id":"inv/lib/where.sql"}]""")
        template(WS_ID, "inv/lib/a.sql", 1, "-- a", library = true, imports = imports("inv/lib/b.sql" to 1))
        template(WS_ID, "inv/lib/b.sql", 1, "-- b", library = true, imports = imports("inv/lib/a.sql" to 1))
        template(WS_ID, "inv/picker_cycle.sql", 1, "SELECT 1 AS value", imports = imports("inv/lib/a.sql" to 1))
        (1..CHAIN).forEach { level ->
            val next = if (level < CHAIN) imports("inv/lib/d${level + 1}.sql" to 1) else "[]"
            template(WS_ID, "inv/lib/d$level.sql", 1, "-- level $level", library = true, imports = next)
        }
        template(WS_ID, "inv/picker_deep.sql", 1, "SELECT 1 AS value", imports = imports("inv/lib/d1.sql" to 1))
        // Exists only in the other workspace, where it binds the name: a pin is resolved in the set's OWN workspace.
        template(OTHER_ID, "inv/elsewhere.sql", 1, "SELECT :end_user_id AS value, 'x' AS display_value, FALSE AS is_default")
        seedClean()

        set(SET_RESERVED, "inv/sets/reserved", current = 2)
        setVersion(SET_RESERVED, 1, "RELEASED", "[${constants("region")},$RESERVED_CONTROL]")
        setVersion(SET_RESERVED, 2, "RELEASED", "[${constants("region")}]")
        set(SET_INDIRECT, "inv/sets/indirect", current = null)
        setVersion(SET_INDIRECT, 1, "DRAFT", "[${picker("child", "inv/picker_indirect.sql")}]")
        set(SET_FRAGMENTED, "inv/sets/fragmented", current = 1)
        setVersion(SET_FRAGMENTED, 1, "RELEASED", "[${picker("child", "inv/picker_fragment.sql")}]")
        set(SET_UNRESOLVED, "inv/sets/unresolved", current = null)
        setVersion(
            SET_UNRESOLVED,
            1,
            "DISCARDED",
            "[${picker("away", "inv/elsewhere.sql")},${picker("broken", "inv/picker_broken.sql")}]",
        )
        set(SET_DEPENDENCIES, "inv/sets/dependencies", current = 1)
        setVersion(
            SET_DEPENDENCIES,
            1,
            "RELEASED",
            "[${picker("ineligible", "inv/picker_ineligible.sql")},${picker("malformed", "inv/picker_malformed.sql")}]",
        )
        set(SET_CYCLE, "inv/sets/cycle", current = 1)
        setVersion(SET_CYCLE, 1, "RELEASED", "[${picker("cycle", "inv/picker_cycle.sql")}]")
        set(SET_DEEP, "inv/sets/deep", current = 1)
        setVersion(SET_DEEP, 1, "RELEASED", "[${picker("deep", "inv/picker_deep.sql")}]")
    }

    /** The genuinely clean set: two plain pickers (one pinned at the version that does NOT bind) and a constants control. */
    private fun seedClean() {
        template(WS_ID, "inv/plain.sql", 1, "SELECT 'a' AS value, 'A' AS display_value, FALSE AS is_default ORDER BY 1")
        template(WS_ID, "inv/exact.sql", 1, "SELECT :end_user_id AS value, 'x' AS display_value, FALSE AS is_default")
        template(WS_ID, "inv/exact.sql", 2, "SELECT 'b' AS value, 'B' AS display_value, FALSE AS is_default ORDER BY 1")
        set(SET_CLEAN, "inv/sets/clean", current = 2)
        setVersion(SET_CLEAN, 1, "DISCARDED", "[${constants("mode")}]")
        setVersion(
            SET_CLEAN,
            2,
            "RELEASED",
            "[${picker("plain", "inv/plain.sql")},${picker("exact", "inv/exact.sql", version = 2)}]",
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
        version: Int = 1,
    ): String =
        """{"name":"$name","label":"L","type":"STRING","kind":"SELECT","cardinality":"SINGLE",""" +
            """"source":{"template":{"id":"$template","version":$version},"datasource":"inv-src"}}"""

    private fun constants(name: String): String =
        """{"name":"$name","label":"L","type":"STRING","kind":"SELECT","cardinality":"SINGLE",""" +
            """"source":{"constants":[{"value":"a","display_value":"A","is_default":true}]}}"""

    private fun sql(statement: String) =
        connection(seeding).use { connection -> connection.createStatement().use { it.execute(statement) } }

    private fun connection(database: SharedE2e.SharedPostgresRef = db) =
        DriverManager.getConnection(database.jdbcUrl, database.username, database.password)

    private companion object {
        const val MARKER = "-- #1135 picker inventory"
        const val PACKAGED_DOC = "docs/dashboards.md"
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
        const val SET_FRAGMENTED = "e1358200-0000-0000-0000-000000000005"
        const val SET_DEPENDENCIES = "e1358200-0000-0000-0000-000000000006"
        const val SET_CYCLE = "e1358200-0000-0000-0000-000000000007"
        const val SET_DEEP = "e1358200-0000-0000-0000-000000000008"

        const val TIMEOUT_ANCHOR = "SET LOCAL statement_timeout = '60s';"
        const val HEADER = "workspace|"
        const val COMPLETE = "inventory_complete"
        const val COMPLETION_FIELD = 5

        /** One import chain longer than the product's ten levels below the picker's template. */
        const val CHAIN = 12

        /** Set versions, controls and walked pins and imports the seeded history holds — the completion row's counts. */
        const val VERSIONS_SEEDED = 10
        const val CONTROLS_SEEDED = 14
        const val WALKED = 28

        const val PICKER_USING_WHERE = "SELECT id AS value, id AS display_value, FALSE AS is_default FROM kids WHERE <@w.where/> ORDER BY 1"
        const val FRAGMENTED_READER =
            "<#assign a = \":end_\"><#assign b = \"user_id\">" +
                "SELECT child AS value, child AS display_value, FALSE AS is_default FROM kids WHERE parent = \${a}\${b} ORDER BY 1"
        const val RESERVED_CONTROL = """{"name":"end_user_id","label":"Old","type":"STRING","kind":"INPUT","cardinality":"SINGLE"}"""

        private val DEEP_PATH = (1..11).joinToString(" > ", prefix = "inv/picker_deep.sql@1 > ") { "inv/lib/d$it.sql@1" }

        /** workspace | set | version | status | current | field | pin path | kind — in the procedure's own order. */
        val EXPECTED =
            listOf(
                "inventory | inv/sets/cycle | 1 | RELEASED | t | parameters[0].source.template | " +
                    "inv/picker_cycle.sql@1 > inv/lib/a.sql@1 > inv/lib/b.sql@1 > inv/lib/a.sql@1 | cycle",
                "inventory | inv/sets/deep | 1 | RELEASED | t | parameters[0].source.template | $DEEP_PATH | cutoff",
                "inventory | inv/sets/dependencies | 1 | RELEASED | t | parameters[0].source.template | " +
                    "inv/picker_ineligible.sql@1 > inv/plain_lib.sql@1 | ineligible_dependency",
                "inventory | inv/sets/dependencies | 1 | RELEASED | t | parameters[1].source.template | " +
                    "inv/picker_malformed.sql@1 > inv/lib/where.sql@ | malformed_dependency",
                "inventory | inv/sets/fragmented | 1 | RELEASED | t | parameters[0].source.template | " +
                    "inv/picker_fragment.sql@1 | dynamic_template",
                "inventory | inv/sets/indirect | 1 | DRAFT | f | parameters[0].source.template | " +
                    "inv/picker_indirect.sql@1 | dynamic_template",
                "inventory | inv/sets/indirect | 1 | DRAFT | f | parameters[0].source.template | " +
                    "inv/picker_indirect.sql@1 > inv/lib/where.sql@1 | names_end_user",
                "inventory | inv/sets/reserved | 1 | RELEASED | f | parameters[1].name |  | reserved_control",
                "inventory | inv/sets/unresolved | 1 | DISCARDED | f | parameters[0].source.template | " +
                    "inv/elsewhere.sql@1 | unresolved_pin",
                "inventory | inv/sets/unresolved | 1 | DISCARDED | f | parameters[1].source.template | " +
                    "inv/picker_broken.sql@1 | dynamic_template",
                "inventory | inv/sets/unresolved | 1 | DISCARDED | f | parameters[1].source.template | " +
                    "inv/picker_broken.sql@1 > inv/lib/missing.sql@4 | unresolved_pin",
            )
    }
}
