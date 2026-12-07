package co.datapipelines.parameters

import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test

/**
 * The selector binds (record §6.2, P29): [SelectorBinds]' own rules over the dialect reader it shares with the
 * classification of `:end_user_id` (#1135 r3 F1) — list expansion, the empty list, the slices, the missing bind and the
 * bare `?`, and each dialect's quotes and comments at the translation boundary (a quoted or commented `:name` stays
 * text and takes no position; the JDBC positions are the remaining binds in order).
 */
class SelectorBindsTest {
    private fun translate(
        sql: String,
        binds: Map<String, Any?>,
        maxBinds: Int = 2_000,
        dialect: Dialect = Dialect.POSTGRES,
    ) = SelectorBinds.translate(sql, dialect, binds, maxBinds)

    @Test
    fun `a MULTI parent binds as one placeholder per member, the values flattened to match`() {
        val translated =
            translate(
                "SELECT v FROM t WHERE r IN (:regions) AND c = :country",
                mapOf(
                    "regions" to listOf("a", "b", "c"),
                    "country" to "US",
                ),
            )

        translated shouldBe
            SelectorBinds.Translation.Translated("SELECT v FROM t WHERE r IN (?, ?, ?) AND c = ?", listOf("a", "b", "c", "US"))
    }

    @Test
    fun `an empty MULTI binds as IN (NULL) - one placeholder holding null, never a literal`() {
        translate("SELECT v FROM t WHERE r IN (:regions)", mapOf("regions" to emptyList<String>())) shouldBe
            SelectorBinds.Translation.Translated("SELECT v FROM t WHERE r IN (?)", listOf(null))
    }

    @Test
    fun `a list referenced twice expands at both places`() {
        translate(
            "SELECT :regions_count AS n WHERE a IN (:regions) OR b IN (:regions)",
            mapOf(
                "regions" to listOf(1, 2),
                "regions_count" to 2,
            ),
        ) shouldBe
            SelectorBinds.Translation.Translated("SELECT ? AS n WHERE a IN (?, ?) OR b IN (?, ?)", listOf(2, 1, 2, 1, 2))
    }

    @Test
    fun `the in_list slices deal the list in order across the slices the SQL names`() {
        val list = listOf("a", "b", "c", "d", "e")

        translate("SELECT 1 WHERE (r IN (:regions__1) OR r IN (:regions__2))", mapOf("regions" to list)) shouldBe
            SelectorBinds.Translation.Translated("SELECT 1 WHERE (r IN (?, ?, ?) OR r IN (?, ?))", list)
    }

    @Test
    fun `a slice with nothing dealt to it binds IN (NULL)`() {
        translate(
            "SELECT 1 WHERE (r IN (:regions__1) OR r IN (:regions__2) OR r IN (:regions__3))",
            mapOf("regions" to listOf("a")),
        ) shouldBe
            SelectorBinds.Translation.Translated("SELECT 1 WHERE (r IN (?) OR r IN (?) OR r IN (?))", listOf("a", null, null))
    }

    @Test
    fun `a bind with no value is refused, never bound as null`() {
        translate("SELECT 1 WHERE a = :country AND b = :state", mapOf("country" to "US")) shouldBe
            SelectorBinds.Translation.Missing("state")
        // A slice of something that is not a bound LIST is not a slice.
        translate("SELECT 1 WHERE a IN (:country__1)", mapOf("country" to "US")) shouldBe SelectorBinds.Translation.Missing("country__1")
    }

    @Test
    fun `a bound null stays a null bind - the author's SQL handles the unresolved parent`() {
        translate("SELECT 1 WHERE (:country IS NULL OR c = :country)", mapOf("country" to null)) shouldBe
            SelectorBinds.Translation.Translated("SELECT 1 WHERE (? IS NULL OR c = ?)", listOf(null, null))
    }

    @Test
    fun `max-binds-per-statement counts every EXPANDED placeholder - the bound itself is allowed`() {
        val sql = "SELECT 1 WHERE r IN (:regions) AND c = :country"
        translate(sql, mapOf("regions" to List(1_999) { it }, "country" to "US"), maxBinds = 2_000)
            .shouldBeInstanceOf<SelectorBinds.Translation.Translated>()
            .values.size shouldBe 2_000
        translate(sql, mapOf("regions" to List(2_000) { it }, "country" to "US"), maxBinds = 2_000) shouldBe
            SelectorBinds.Translation.TooManyBinds(2_001, 2_000)
    }

    @Test
    fun `quotes, comments and casts are text in every dialect - only the remaining binds take positions, in order`() {
        translate("SELECT a::text, ':not_a_bind' AS q -- :nor_this\nFROM t WHERE c = :country", mapOf("country" to "US")) shouldBe
            SelectorBinds.Translation.Translated("SELECT a::text, ':not_a_bind' AS q -- :nor_this\nFROM t WHERE c = ?", listOf("US"))
    }

    @Test
    fun `each dialect's own quoting - the forms Spring's parser read as binds - is text at the translation boundary`() {
        val binds = mapOf("a" to 1, "b" to 2)
        mapOf(
            Dialect.MYSQL to "SELECT :a, 'it\\'s :x' # :y\n, :b",
            Dialect.POSTGRES to "SELECT :a, E'it\\'s :x', \$q\$ :y \$q\$, /* /* :z */ :w */ :b",
            Dialect.MSSQL to "SELECT :a AS [x]]:y], :b",
            Dialect.SQLITE to "SELECT :a AS [x:y], :b",
            Dialect.ORACLE to "SELECT :a, q'[ :x ]' FROM dual WHERE 2 = :b",
            Dialect.H2 to "SELECT :a, \$\$ :x \$\$, :b",
        ).forEach { (dialect, sql) ->
            withClue("$dialect $sql") {
                val translated = translate(sql, binds, dialect = dialect).shouldBeInstanceOf<SelectorBinds.Translation.Translated>()
                translated.values shouldBe listOf(1, 2)
                translated.sql.count { it == '?' } shouldBe 2
                translated.sql.startsWith("SELECT ?") shouldBe true
                translated.sql.endsWith("?") shouldBe true
            }
        }
    }

    @Test
    fun `a dialect where the construct is not a quote binds the name - the reading follows the datasource's dialect`() {
        // '#' is a comment only in MySQL; in Postgres the line goes on and :b is a bind.
        translate("SELECT :a # :b\n", mapOf("a" to 1, "b" to 2), dialect = Dialect.POSTGRES) shouldBe
            SelectorBinds.Translation.Translated("SELECT ? # ?\n", listOf(1, 2))
        translate("SELECT :a # :b\n", mapOf("a" to 1), dialect = Dialect.MYSQL) shouldBe
            SelectorBinds.Translation.Translated("SELECT ? # :b\n", listOf(1))
    }

    @Test
    fun `a statement that ends inside a quote or a block comment is refused before any value is placed`() {
        translate("SELECT :a, 'open", mapOf("a" to 1)).shouldBeInstanceOf<SelectorBinds.Translation.Refused>()
        translate("SELECT :a /* open", mapOf("a" to 1)).shouldBeInstanceOf<SelectorBinds.Translation.Refused>()
    }

    @Test
    fun `a bare question mark is refused as data, never thrown and never bound null`() {
        translate("SELECT 1 WHERE a = ? AND b = :country", mapOf("country" to "US")).shouldBeInstanceOf<SelectorBinds.Translation.Refused>()
        translate("SELECT 1 WHERE a = ?", emptyMap()).shouldBeInstanceOf<SelectorBinds.Translation.Refused>()
        // Inside a literal it is text, not a placeholder.
        translate("SELECT '?' AS q WHERE b = :country", mapOf("country" to "US")).shouldBeInstanceOf<SelectorBinds.Translation.Translated>()
    }

    /**
     * #1135 r4 F1 — PostgreSQL JDBC's escape for a literal `?` operator: `??`, `??|` and `??&` reach the driver as written
     * (it sends `?`, `?|`, `?&`) and take no bind position, as Spring's parser left them before r3. A neighbouring named
     * bind keeps its position; a single bare `?` is still refused, and a `???` is the escape followed by a bare `?`. The
     * escape belongs to the PostgreSQL driver alone.
     */
    @Test
    fun `the three escaped JSON operators are operators with no position - a neighbouring named bind keeps its own`() {
        listOf("??", "??|", "??&").forEach { operator ->
            val right = if (operator == "??") "'k'" else "array['k']"
            withClue(operator) {
                translate("SELECT v FROM t WHERE doc $operator $right AND r = :region ORDER BY 1", mapOf("region" to "north")) shouldBe
                    SelectorBinds.Translation.Translated("SELECT v FROM t WHERE doc $operator $right AND r = ? ORDER BY 1", listOf("north"))
                translate("SELECT v FROM t WHERE r = :region AND doc $operator $right", mapOf("region" to "north")) shouldBe
                    SelectorBinds.Translation.Translated("SELECT v FROM t WHERE r = ? AND doc $operator $right", listOf("north"))
            }
        }
        translate("SELECT v FROM t WHERE doc ??? 'k'", emptyMap()).shouldBeInstanceOf<SelectorBinds.Translation.Refused>()
        translate("SELECT v FROM t WHERE doc ? 'k'", emptyMap()).shouldBeInstanceOf<SelectorBinds.Translation.Refused>()
        // The escape is the PostgreSQL driver's: another dialect's driver reads `??` as two placeholders, refused here.
        translate("SELECT v FROM t WHERE doc ?? 'k'", emptyMap(), dialect = Dialect.MYSQL)
            .shouldBeInstanceOf<SelectorBinds.Translation.Refused>()
    }
}
