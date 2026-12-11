package co.datapipelines.integration

import java.lang.reflect.InvocationTargetException
import java.sql.DriverManager

/**
 * The metadata history [PickerInventoryProcedureTest] runs the documented inventory over (#1135 r5 F8): a scratch database
 * migrated by the application's shipped Flyway scripts and seeded past every validator. [planted] holds every case the
 * inventory must report; [clean] holds only what it may clear. Flyway is driven by reflection: it is a runtime-only
 * dependency of the app module (the [PublishedMethodDowngradeBarrierIntegrationTest] precedent).
 */
internal class PickerInventoryHistory(
    private val database: SharedE2e.SharedPostgresRef,
) {
    fun migrate() {
        MetadataLogins.provision(database.jdbcUrl, database.username, database.password)
        val flywayClass = Class.forName("org.flywaydb.core.Flyway")
        val configuration = flywayClass.getMethod("configure").invoke(null)
        val type = configuration.javaClass
        type
            .getMethod("dataSource", String::class.java, String::class.java, String::class.java)
            .invoke(configuration, database.jdbcUrl, database.username, database.password)
        type.getMethod("placeholders", Map::class.java).invoke(configuration, mapOf("runtimeRole" to MetadataLogins.RUNTIME))
        type.getMethod("locations", Array<String>::class.java).invoke(configuration, arrayOf("classpath:db/migration"))
        val flyway = type.getMethod("load").invoke(configuration)
        try {
            flyway.javaClass.getMethod("migrate").invoke(flyway)
        } catch (failure: InvocationTargetException) {
            throw IllegalStateException(failure.targetException.message, failure)
        }
    }

    /** The people, the two workspaces and the two datasources (one PostgreSQL, one H2) every history uses. */
    private fun people() {
        sql(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                "('$USER_ID', 'inventory@e2e.test', 'Inventory', 'test', 'inventory-sub', TRUE, TRUE)",
        )
        sql("INSERT INTO workspaces (id, name, display_name) VALUES ('$WS_ID', '$WS', 'Inventory'), ('$OTHER_ID', '$OTHER', 'Other')")
        sql(
            "INSERT INTO datasources (name, display_name, dialect, jdbc_url, username, credential_encrypted, created_by, " +
                "owner_workspace_id) VALUES ('$SRC', 'Src', 'POSTGRES', 'jdbc:postgresql://inventory/src', 'u', 'x'::bytea, " +
                "'$USER_ID', '$WS_ID'), ('$H2', 'H2', 'H2', 'jdbc:h2:mem:inventory', 'sa', 'x'::bytea, '$USER_ID', '$WS_ID'), " +
                "('$ORA', 'Ora', 'ORACLE', 'jdbc:oracle:thin:@inventory:1521/src', 'u', 'x'::bytea, '$USER_ID', '$WS_ID')",
        )
    }

    /**
     * Every case the inventory must report: r4's planted history (a reserved control in a noncurrent version, an indirect
     * reader, a fragmented reader on H2, unresolved pins, an ineligible and a malformed import, a cycle, a chain past ten
     * levels); r4's two false clearances (lexically incomplete plain SQL, a datasource named with no pin); malformed
     * imports (no alias, an alias that is not a name) and control shapes (not a control, a version written as a string);
     * a wide graph at the expansion limit and one past it; and a set whose working version is clean while its historical
     * version reads the end user on H2. r6 (r5's two false clearances): a non-library picker template that imports
     * itself (on H2) and one that a library imports back, and Oracle `q'…'` text the lexer never closes.
     */
    fun planted() {
        people()
        template(WS_ID, "inv/lib/where.sql", 1, "<#macro where>parent = :end_user_id</#macro>", library = true)
        template(WS_ID, "inv/picker_indirect.sql", 1, PICKER_USING_WHERE, imports = imports("inv/lib/where.sql" to 1))
        template(WS_ID, "inv/picker_fragment.sql", 1, FRAGMENTED_READER)
        template(WS_ID, "inv/picker_broken.sql", 1, PICKER_USING_WHERE, imports = imports("inv/lib/missing.sql" to 4))
        template(WS_ID, "inv/plain_lib.sql", 1, "-- not a library")
        template(WS_ID, "inv/picker_ineligible.sql", 1, "SELECT 1 AS value", imports = imports("inv/plain_lib.sql" to 1))
        template(WS_ID, "inv/picker_malformed.sql", 1, "SELECT 1 AS value", imports = """[{"id":"inv/lib/where.sql"}]""")
        template(WS_ID, "inv/lib/a.sql", 1, "SELECT 1", library = true, imports = imports("inv/lib/b.sql" to 1))
        template(WS_ID, "inv/lib/b.sql", 1, "SELECT 1", library = true, imports = imports("inv/lib/a.sql" to 1))
        template(WS_ID, "inv/picker_cycle.sql", 1, "SELECT 1 AS value", imports = imports("inv/lib/a.sql" to 1))
        (1..CHAIN).forEach { level ->
            val next = if (level < CHAIN) imports("inv/lib/d${level + 1}.sql" to 1) else "[]"
            template(WS_ID, "inv/lib/d$level.sql", 1, "SELECT $level", library = true, imports = next)
        }
        template(WS_ID, "inv/picker_deep.sql", 1, "SELECT 1 AS value", imports = imports("inv/lib/d1.sql" to 1))
        // Exists only in the other workspace, where it binds the name: a pin is resolved in the set's OWN workspace.
        template(OTHER_ID, "inv/elsewhere.sql", 1, "SELECT :end_user_id AS value, 'x' AS display_value, FALSE AS is_default")
        // r4 false clearance 1: plain SQL whose open quote no text search can follow, and no watched name in it.
        template(WS_ID, "inv/picker_open_quote.sql", 1, "SELECT 'a AS value, 'A' AS display_value, FALSE AS is_default")
        template(WS_ID, "inv/picker_alias.sql", 1, "SELECT 1 AS value", imports = """[{"id":"inv/plain.sql","version":1}]""")
        val badAlias = """[{"id":"inv/plain.sql","version":1,"alias":"1x"}]"""
        template(WS_ID, "inv/picker_badalias.sql", 1, "SELECT 1 AS value", imports = badAlias)
        wide(WIDE_AT_LIMIT)
        wide(WIDE_AT_LIMIT + 1)
        template(WS_ID, "inv/picker_hist.sql", 1, "$KIDS WHERE parent = :end_user_id ORDER BY 1")
        template(WS_ID, "inv/picker_hist.sql", 2, "$KIDS ORDER BY 1")
        reentryAndOracle()
        clean()
        sets()
    }

    private fun sets() {
        parameterSet(
            "inv/sets/reserved",
            2,
            1 to "RELEASED" to "[${constants("region")},$RESERVED_CONTROL]",
            2 to "RELEASED" to "[${constants("region")}]",
        )
        parameterSet("inv/sets/indirect", null, 1 to "DRAFT" to "[${picker("child", "inv/picker_indirect.sql")}]")
        parameterSet("inv/sets/fragmented", 1, 1 to "RELEASED" to "[${picker("child", "inv/picker_fragment.sql", datasource = H2)}]")
        parameterSet(
            "inv/sets/unresolved",
            null,
            1 to "DISCARDED" to "[${picker("away", "inv/elsewhere.sql")},${picker("broken", "inv/picker_broken.sql")}]",
        )
        val dependencies =
            listOf(
                picker("ineligible", "inv/picker_ineligible.sql"),
                picker("malformed", "inv/picker_malformed.sql"),
                picker("noalias", "inv/picker_alias.sql"),
                picker("badalias", "inv/picker_badalias.sql"),
            )
        parameterSet("inv/sets/dependencies", 1, 1 to "RELEASED" to dependencies.joinToString(",", "[", "]"))
        parameterSet("inv/sets/cycle", 1, 1 to "RELEASED" to "[${picker("cycle", "inv/picker_cycle.sql")}]")
        parameterSet("inv/sets/deep", 1, 1 to "RELEASED" to "[${picker("deep", "inv/picker_deep.sql")}]")
        parameterSet("inv/sets/incomplete", 1, 1 to "RELEASED" to "[${picker("open", "inv/picker_open_quote.sql")}]")
        // r4 false clearance 2: a datasource named with no pin; then a value that is not a control, and a string version.
        val noPin = """{"name":"nopin","label":"L","type":"STRING","kind":"SELECT","cardinality":"SINGLE","source":{"datasource":"$SRC"}}"""
        val stringVersion = picker("strver", "inv/plain.sql").replace("\"version\":1", "\"version\":\"1\"")
        parameterSet("inv/sets/shapes", 1, 1 to "DRAFT" to "[$noPin,\"not a control\",$stringVersion]")
        parameterSet(
            "inv/sets/wide",
            1,
            1 to "RELEASED" to
                "[${picker("at_limit", "inv/picker_wide$WIDE_AT_LIMIT.sql")}," +
                "${picker("past_limit", "inv/picker_wide${WIDE_AT_LIMIT + 1}.sql")}]",
        )
        reentryAndOracleSets()
        // The contrast: the working version (2) is clean; the historical version (1) reads the end user on H2.
        parameterSet(
            "inv/sets/history",
            2,
            1 to "RELEASED" to "[${picker("child", "inv/picker_hist.sql", 1, H2)}]",
            2 to "RELEASED" to "[${picker("child", "inv/picker_hist.sql", 2, H2)}]",
        )
    }

    /**
     * r5's two false clearances (r6 F8-A, F8-B): each body is clean plain SQL to r5's text test, yet the product reads
     * each closure as undecided — a picker template met again below itself is a cycle and, not being a library, an
     * ineligible import; an Oracle `q'(` or `Q'{` literal ends only at `)'` or `}'`, so the statement never ends.
     */
    private fun reentryAndOracle() {
        template(WS_ID, "inv/picker_self.sql", 1, "SELECT 1 AS value", imports = imports("inv/picker_self.sql" to 1))
        template(WS_ID, "inv/lib/loop.sql", 1, "SELECT 1", library = true, imports = imports("inv/picker_loop.sql" to 1))
        template(WS_ID, "inv/picker_loop.sql", 1, "SELECT 1 AS value", imports = imports("inv/lib/loop.sql" to 1))
        template(WS_ID, "inv/picker_qquote.sql", 1, "SELECT q'(hello' AS value FROM dual", dialect = "ORACLE")
        template(WS_ID, "inv/picker_qquote_upper.sql", 1, "SELECT Q'{hello' AS value FROM dual", dialect = "ORACLE")
    }

    private fun reentryAndOracleSets() {
        val reentry = listOf(picker("self", "inv/picker_self.sql", datasource = H2), picker("loop", "inv/picker_loop.sql"))
        parameterSet("inv/sets/reentry", 1, 1 to "RELEASED" to reentry.joinToString(",", "[", "]"))
        val oracle =
            listOf(
                picker("lower", "inv/picker_qquote.sql", datasource = ORA),
                picker("upper", "inv/picker_qquote_upper.sql", datasource = ORA),
            )
        parameterSet("inv/sets/oracle", 1, 1 to "RELEASED" to oracle.joinToString(",", "[", "]"))
    }

    /**
     * Only r5's two false clearances beside the clean history: on the r5 procedure this whole history read CLEAR with
     * zero findings, the false all-clear itself; it must read REVIEW with exactly their findings.
     */
    fun reentryAndOracleOnly() {
        people()
        reentryAndOracle()
        clean()
        reentryAndOracleSets()
    }

    /** The clean-only history: plain pickers (one on H2, one pinned at the version that does NOT bind), constants, an input. */
    fun cleanOnly() {
        people()
        clean()
    }

    private fun clean() {
        template(WS_ID, "inv/plain.sql", 1, "SELECT 'a' AS value, 'A' AS display_value, FALSE AS is_default ORDER BY 1")
        template(WS_ID, "inv/exact.sql", 1, "SELECT :end_user_id AS value, 'x' AS display_value, FALSE AS is_default")
        template(WS_ID, "inv/exact.sql", 2, "SELECT 'b' AS value, 'it''s' AS display_value, FALSE AS is_default ORDER BY 1")
        val free = """{"name":"free","label":"F","type":"STRING","kind":"INPUT","cardinality":"SINGLE"}"""
        val working =
            listOf(
                picker("plain", "inv/plain.sql"),
                picker("exact", "inv/exact.sql", 2),
                picker("h2plain", "inv/plain.sql", datasource = H2),
                free,
            )
        parameterSet(
            "inv/sets/clean",
            2,
            1 to "DISCARDED" to "[${constants("mode")}]",
            2 to "RELEASED" to working.joinToString(",", "[", "]"),
        )
    }

    /** A picker importing [width] distinct plain libraries, written in two statements. */
    private fun wide(width: Int) {
        sql(
            "INSERT INTO templates (id, name, display_name, description, current_version, workspace_id, created_by) " +
                "SELECT gen_random_uuid(), 'inv/wide$width/l' || g || '.sql', 'w', '', 1, '$WS_ID', '$USER_ID' " +
                "FROM generate_series(1, $width) g",
        )
        sql(
            "INSERT INTO template_versions (template_id, version, engine, dialect, is_library, imports_json, body, body_hash, status, " +
                "created_by, released_by, released_at) SELECT id, 1, 'freemarker', 'POSTGRES', TRUE, '[]', 'SELECT 1', 'seed-' || name, " +
                "'RELEASED', '$USER_ID', '$USER_ID', NOW() FROM templates WHERE workspace_id = '$WS_ID' AND name LIKE 'inv/wide$width/l%'",
        )
        val imports =
            "(SELECT jsonb_agg(jsonb_build_object('id', 'inv/wide$width/l' || g || '.sql', 'version', 1, 'alias', 'l' || g)) " +
                "FROM generate_series(1, $width) g)"
        template(WS_ID, "inv/picker_wide$width.sql", 1, "SELECT 1 AS value", importsSql = imports)
    }

    private fun template(
        workspace: String,
        name: String,
        version: Int,
        body: String,
        library: Boolean = false,
        imports: String = "[]",
        importsSql: String = "'$imports'::jsonb",
        dialect: String = "POSTGRES",
    ) {
        sql(
            "INSERT INTO templates (id, name, display_name, description, current_version, workspace_id, created_by) " +
                "VALUES (gen_random_uuid(), '$name', '$name', '', 1, '$workspace', '$USER_ID') ON CONFLICT (workspace_id, name) DO NOTHING",
        )
        sql(
            "INSERT INTO template_versions (template_id, version, engine, dialect, is_library, imports_json, body, body_hash, status, " +
                "created_by, released_by, released_at) SELECT id, $version, 'freemarker', '$dialect', $library, $importsSql, " +
                "'${body.replace("'", "''")}', 'seed-$name-$version', 'RELEASED', '$USER_ID', '$USER_ID', NOW() " +
                "FROM templates WHERE workspace_id = '$workspace' AND name = '$name'",
        )
    }

    /** A set named [name] in the inventory workspace and its versions, each `version to status to parameters`. */
    private fun parameterSet(
        name: String,
        current: Int?,
        vararg versions: Pair<Pair<Int, String>, String>,
    ) {
        val id = java.util.UUID.nameUUIDFromBytes(name.toByteArray())
        sql(
            "INSERT INTO parameter_sets (id, workspace_id, name, display_name, current_version, created_by) " +
                "VALUES ('$id', '$WS_ID', '$name', 'Inventory', ${current ?: "NULL"}, '$USER_ID')",
        )
        versions.forEach { (key, parameters) ->
            val (version, status) = key
            val released = if (status == "DRAFT") "NULL, NULL" else "NOW(), '$USER_ID'"
            val discarded = if (status == "DISCARDED") "NOW(), '$USER_ID'" else "NULL, NULL"
            val body = "{\"display_name\":\"Inventory\",\"parameters\":$parameters}".replace("'", "''")
            sql(
                "INSERT INTO parameter_set_versions (parameter_set_id, version, body_json, status, body_hash, created_by, " +
                    "released_at, released_by, discarded_at, discarded_by) VALUES ('$id', $version, '$body'::jsonb, '$status', " +
                    "'seed-$id-$version', '$USER_ID', $released, $discarded)",
            )
        }
    }

    private fun imports(vararg pins: Pair<String, Int>): String =
        pins.withIndex().joinToString(",", "[", "]") { (n, pin) -> """{"id":"${pin.first}","version":${pin.second},"alias":"w$n"}""" }

    private fun picker(
        name: String,
        template: String,
        version: Int = 1,
        datasource: String = SRC,
    ): String =
        """{"name":"$name","label":"L","type":"STRING","kind":"SELECT","cardinality":"SINGLE",""" +
            """"source":{"template":{"id":"$template","version":$version},"datasource":"$datasource"}}"""

    private fun constants(name: String): String =
        """{"name":"$name","label":"L","type":"STRING","kind":"SELECT","cardinality":"SINGLE",""" +
            """"source":{"constants":[{"value":"a","display_value":"A","is_default":true}]}}"""

    private fun sql(statement: String) =
        DriverManager.getConnection(database.jdbcUrl, database.username, database.password).use { connection ->
            connection.createStatement().use { it.execute(statement) }
        }

    companion object {
        const val USER_ID = "e1358000-0000-0000-0000-000000000001"
        const val WS = "inventory"
        const val WS_ID = "e1358100-0000-0000-0000-000000000001"
        const val OTHER = "inventory_other"
        const val OTHER_ID = "e1358100-0000-0000-0000-000000000002"
        const val SRC = "inv-src"
        const val H2 = "inv-h2"
        const val ORA = "inv-ora"

        /** One import chain longer than the product's ten levels below the picker's template. */
        const val CHAIN = 12

        /** The product's expansion limit: a picker reaching this many template versions is walked; one more is cut off. */
        const val WIDE_AT_LIMIT = 10_000

        const val KIDS = "SELECT child AS value, child AS display_value, FALSE AS is_default FROM kids"
        const val PICKER_USING_WHERE =
            "SELECT id AS value, id AS display_value, FALSE AS is_default FROM kids WHERE <@w0.where/> ORDER BY 1"
        const val FRAGMENTED_READER =
            "<#assign a = \":end_\"><#assign b = \"user_id\">" +
                "SELECT child AS value, child AS display_value, FALSE AS is_default FROM kids WHERE parent = \${a}\${b} ORDER BY 1"
        const val RESERVED_CONTROL = """{"name":"end_user_id","label":"Old","type":"STRING","kind":"INPUT","cardinality":"SINGLE"}"""
    }
}
