package co.datapipelines.application.results

import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import org.junit.jupiter.api.Test

/** #1288 A.3 — the clock, random and sequence reads a template's own text carries, and the closure they are looked for in. */
class VolatileSourceScanTest {
    @Test
    fun `SQL that reads a clock, a random source or a sequence is found, in any case`() {
        mapOf(
            "SELECT NOW()" to "now",
            "SELECT pg_catalog.now ()" to "now",
            "SELECT CURRENT_DATE - 7" to "current_date",
            "SELECT * FROM t WHERE at > current_timestamp(3)" to "current_timestamp",
            "SELECT LOCALTIME" to "localtime",
            "SELECT sysdate FROM dual" to "sysdate",
            "SELECT gen_random_uuid()" to "gen_random_uuid",
            "SELECT * FROM t ORDER BY random()" to "random",
            "SELECT nextval('s')" to "nextval",
            "SELECT * FROM t TABLESAMPLE SYSTEM (10)" to "tablesample",
            "SELECT DATE '\${.now}'" to ".now",
        ).forEach { (sql, name) ->
            withClue(sql) { VolatileSourceScan.namesIn(TemplateType.SQL, sql) shouldContainExactly listOf(name) }
        }
    }

    @Test
    fun `a bind, a literal, a comment, a column and a longer word are not findings`() {
        listOf(
            "SELECT * FROM t WHERE d = :current_date",
            "SELECT 'now()' AS label",
            "SELECT 'it''s now()' AS label",
            "SELECT 1 -- now()\nFROM t",
            "SELECT 1 /* random() */ FROM t",
            "<#-- .now and now() --> SELECT 1",
            "SELECT t.current_date, t.now FROM t",
            "SELECT \"current_date\" FROM t",
            "SELECT last_updated_now(x), nowhere, current_dates FROM t",
            "SELECT \${current_date} FROM t",
        ).forEach { sql -> withClue(sql) { VolatileSourceScan.namesIn(TemplateType.SQL, sql).shouldBeEmpty() } }
    }

    @Test
    fun `a script's clock and random source are found, and a date built from a value is not`() {
        mapOf(
            "\$now()" to "\$now",
            "rows.(\$millis() - at)" to "\$millis",
            "\$shuffle(rows)" to "\$shuffle",
        ).forEach { (body, name) ->
            withClue(body) {
                VolatileSourceScan.namesIn(TemplateType.JSONATA, body) shouldContainExactly
                    listOf(name)
            }
        }
        mapOf(
            "return Date.now();" to "Date.now",
            "return new Date().getTime();" to "Date",
            "const d = new Date;" to "Date",
            "return Date ( );" to "Date",
            "return Math . random();" to "Math.random",
        ).forEach { (body, name) ->
            withClue(body) {
                VolatileSourceScan.namesIn(TemplateType.JAVASCRIPT, body) shouldContainExactly
                    listOf(name)
            }
        }

        listOf(
            "return new Date(row.at);",
            "// Date.now()\nreturn 1;",
            "return 'Math.random()';",
            "return Date.parse(row.at);",
        ).forEach { body ->
            withClue(body) { VolatileSourceScan.namesIn(TemplateType.JAVASCRIPT, body).shouldBeEmpty() }
        }
        VolatileSourceScan.namesIn(TemplateType.JSONATA, "\$nowhere & '\$now()'").shouldBeEmpty()
    }

    @Test
    fun `a library several imports away is scanned`() {
        val registry =
            MapRegistry(
                template("root", imports = listOf("a")),
                template("a", library = true, imports = listOf("b", "a")),
                template("b", library = true, body = "<#macro since>at > now()</#macro>"),
            )

        VolatileSourceScan.scan(registry, TemplateRef("root", 1)) shouldContainExactly listOf("now")
        ImportClosure.complete(registry, TemplateRef("root", 1)).shouldNotBeNull().map { it.id } shouldContainExactly
            listOf("root", "a", "b")
    }

    @Test
    fun `a closure with a missing or a wrong pin is not complete, and what resolves is still scanned`() {
        val missing = MapRegistry(template("root", imports = listOf("gone"), body = "SELECT now()"))
        val notALibrary = MapRegistry(template("root", imports = listOf("plain")), template("plain"))
        val deep =
            MapRegistry(
                *(0..40).map { template("l$it", library = it > 0, imports = listOf("l${it + 1}")) }.toTypedArray(),
                template("l41", true),
            )

        ImportClosure.complete(missing, TemplateRef("root", 1)).shouldBeNull()
        ImportClosure.complete(missing, TemplateRef("absent", 1)).shouldBeNull()
        ImportClosure.complete(notALibrary, TemplateRef("root", 1)).shouldBeNull()
        ImportClosure.complete(deep, TemplateRef("l0", 1)).shouldBeNull()
        VolatileSourceScan.scan(missing, TemplateRef("root", 1)) shouldContainExactly listOf("now")
    }
}
