package co.datapipelines.lake.profiles

import co.datapipelines.lake.LakeTestDb
import co.datapipelines.lake.definitions.LakeDefinitionFixtures
import co.datapipelines.lake.definitions.LakeDefinitionsHarness
import co.datapipelines.lake.delivery.DeliverySettlementHarness
import co.datapipelines.pipeline.WriteSurface
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * The suites of one test JVM share one database, and no suite may inherit what the one before it wrote into
 * `lake_profiles` (#1348: a planner suite left `production` invalid and the append suites after it were refused).
 * So every reset that empties the managed tables also puts the two built-in profiles back as V61 leaves them
 * (`LakeProfilesMigrationIntegrationTest` holds the fixtures to the migration).
 */
class LakeProfileResetIntegrationTest {
    private val definitions = LakeDefinitionsHarness()
    private val jdbc = definitions.jdbc

    @AfterEach
    fun clean() = definitions.reset()

    @Test
    fun `the definitions reset puts the built-in profiles back after a suite changed them`() {
        leaveProfilesChanged()
        definitions.reset()
        assertBuiltIns()
    }

    @Test
    fun `the delivery reset puts the built-in profiles back after a suite changed them`() {
        leaveProfilesChanged()
        DeliverySettlementHarness().reset()
        assertBuiltIns()
    }

    @Test
    fun `every test source that empties the managed tables restores the built-in profiles`() {
        val sources = LakeTestDb.repoFile("modules/lake/src/test/kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }
        val emptying = sources.filter { EMPTIES_MANAGED_TABLES.containsMatchIn(it.readText()) }.toList()
        emptying.size shouldBeGreaterThanOrEqual KNOWN_SITES
        emptying.filterNot { RESTORE_CALL in it.readText() }.map { it.name }.shouldBeEmpty()
    }

    /** What a suite can leave: invalid built-in values, a cleared seed mark, a custom default, and a table on it. */
    private fun leaveProfilesChanged() {
        definitions.reset()
        jdbc.update("DELETE FROM lake_profiles WHERE name = ?", LEFT_BEHIND)
        jdbc.update(
            "UPDATE lake_profiles SET values_json = CAST(? AS jsonb), seed_pending = FALSE, updated_by = ? WHERE name = 'production'",
            LakeProfileFixtures.document("maintenance.target_file_bytes" to "1073741824"),
            definitions.actor,
        )
        jdbc.update("UPDATE lake_profiles SET values_json = CAST(? AS jsonb) WHERE name = 'development'", LakeProfileFixtures.BUILT_IN)
        jdbc.update("UPDATE lake_profiles SET is_default = FALSE WHERE is_default")
        jdbc.update(
            "INSERT INTO lake_profiles (name, is_default, values_json, created_by, updated_by) VALUES (?, TRUE, CAST(? AS jsonb), ?, ?)",
            LEFT_BEHIND,
            LakeProfileFixtures.BUILT_IN,
            definitions.actor,
            definitions.actor,
        )
        val table =
            definitions.service.createDraft("sales", "orders", LakeDefinitionFixtures.ORDERS_V1, definitions.actor, WriteSurface.SESSION)
        jdbc.queryForObject(
            "SELECT p.name FROM lake_tables_managed t JOIN lake_profiles p ON p.id = t.profile_id WHERE t.id = ?",
            String::class.java,
            table.tableId,
        ) shouldBe LEFT_BEHIND
    }

    private fun assertBuiltIns() {
        val rows =
            jdbc.queryForList(
                "SELECT name, is_default, seed_pending, created_by, updated_by, values_json::text AS values_json FROM lake_profiles " +
                    "ORDER BY name",
            )
        rows.map { it["name"] } shouldBe listOf("development", "production")
        rows.forEach { row -> (row["created_by"] to row["updated_by"]) shouldBe (null to null) }
        val (development, production) = rows
        (production["is_default"] to production["seed_pending"]) shouldBe (true to true)
        (development["is_default"] to development["seed_pending"]) shouldBe (false to false)
        LakeProfileDocument.parse(production["values_json"] as String) shouldBe LakeProfileFixtures.builtIn()
        LakeProfileDocument.parse(development["values_json"] as String) shouldBe LakeProfileDocument.parse(LakeProfilesHarness.DEVELOPMENT)
    }

    private companion object {
        const val LEFT_BEHIND = "left_behind"
        const val RESTORE_CALL = "restoreBuiltIns("

        /** The five sources that empty the managed tables today; a lower count means the search stopped matching. */
        const val KNOWN_SITES = 5
        val EMPTIES_MANAGED_TABLES = Regex("""TRUNCATE [a-z_, ]*\blake_tables_managed\b""")
    }
}
