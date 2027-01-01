package co.datapipelines.application.configuration

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * Independent inventory check of every shipped setting in `config/settings.yml` against the closed #1430
 * `ProductionRunningValues` allowlist. Uses `SettingsCatalogLoader.loadPackagedReference()` (module classpath only).
 * Any newly added, removed or altered setting descriptor must fail this check until explicitly reviewed.
 */
class ProductionRunningValuesInventoryTest {
    data class InventoryRow(
        val key: String,
        val version: Int,
        val type: String,
        val unit: String?,
        val owner: String,
        val changeVia: String,
        val decision: String,
        val reason: String,
    )

    @Test
    fun `independent inventory matches the packaged catalog and production allowlist exactly`() {
        val catalog = SettingsCatalogLoader.loadPackagedReference()
        val inventory = loadInventory()
        inventory.size shouldBe EXPECTED_TOTAL
        inventory.count { it.decision == "value" } shouldBe EXPECTED_VALUE_COUNT
        inventory.count { it.decision == "presence" } shouldBe 0
        inventory.count { it.decision == "masked" } shouldBe EXPECTED_MASKED_COUNT

        compareInventory(catalog, inventory, ProductionRunningValues.SPECS).shouldBeEmpty()

        val byKey = inventory.associateBy { it.key }
        byKey.getValue("spring.datasource.url").decision shouldBe "masked"
        byKey.getValue("datapipelines.executor.max-concurrent-executions-global").decision shouldBe "masked"
        inventory.filter { it.type == "list_pattern" }.let { rows ->
            rows.size shouldBe EXPECTED_LIST_PATTERNS
            rows.all { it.decision == "masked" } shouldBe true
        }
        inventory.filter { it.type == "map_pattern" }.let { rows ->
            rows.size shouldBe EXPECTED_MAP_PATTERNS
            rows.all { it.decision == "masked" } shouldBe true
        }
        inventory.filter { it.changeVia == "rotation" }.all { it.decision == "masked" } shouldBe true
    }

    @Test
    fun `losing a registry gate or changing a descriptor fails the independent inventory check`() {
        val catalog = SettingsCatalogLoader.loadPackagedReference()
        val inventory = loadInventory()

        // 1. Removing a reviewed approval fails even if production specs omit it.
        val dropped = ProductionRunningValues.SPECS.filterNot { it.key == ProductionRunningValues.POLL_SECONDS }
        withClue("dropping an approved key must fail inventory reconciliation") {
            compareInventory(catalog, inventory, dropped).shouldNotBeEmpty()
        }

        // 2. Adding an unreviewed key (e.g. spring.datasource.url or an innocuous deployment key) to specs fails.
        val leaked =
            ProductionRunningValues.SPECS +
                ProductionRunningValues.Spec(
                    key = "datapipelines.ui.theme",
                    identity = ReviewedSettingIdentity(1, SettingType.STRING, null, SettingOwner.DEPLOYMENT, ChangeVia.DEPLOYMENT),
                    decision = RunningValueDecision.VALUE,
                    reason = "Simulated gate loss",
                    originProof = OriginProof.STARTUP_BINDING,
                )
        withClue("adding an unreviewed approval must fail even if serialization would emit it") {
            compareInventory(catalog, inventory, leaked).shouldNotBeEmpty()
        }

        // 3. A newly introduced setting in a copy of the catalog fails until reviewed.
        val addedRow = inventory.dropLast(1)
        withClue("an unreviewed catalog setting missing from the inventory must fail") {
            compareInventory(catalog, addedRow, ProductionRunningValues.SPECS).shouldNotBeEmpty()
        }

        // 4. A descriptor identity drift (changed version or type) fails.
        val drifted =
            inventory.map { row ->
                if (row.key == ProductionRunningValues.POLL_SECONDS) row.copy(version = 2) else row
            }
        withClue("a changed descriptor version must fail inventory reconciliation") {
            compareInventory(catalog, drifted, ProductionRunningValues.SPECS).shouldNotBeEmpty()
        }
    }

    private fun compareInventory(
        catalog: SettingsCatalog,
        inventory: List<InventoryRow>,
        specs: List<ProductionRunningValues.Spec>,
    ): List<String> {
        val problems = mutableListOf<String>()
        val catalogByKey = catalog.settings.associateBy { it.definition.key }
        val invByKey = inventory.associateBy { it.key }
        val specByKey = specs.associateBy { it.key }
        if (inventory.size != invByKey.size) problems += "duplicate keys in independent inventory"
        (catalogByKey.keys - invByKey.keys).sorted().forEach { problems += "unreviewed catalog key: $it" }
        (invByKey.keys - catalogByKey.keys).sorted().forEach { problems += "stale inventory key: $it" }
        compareDescriptors(catalogByKey, invByKey, problems)
        compareSpecs(invByKey, specByKey, problems)
        return problems
    }

    private fun compareDescriptors(
        catalogByKey: Map<String, InstalledSetting>,
        invByKey: Map<String, InventoryRow>,
        problems: MutableList<String>,
    ) {
        for ((key, row) in invByKey) {
            val installed = catalogByKey[key] ?: continue
            val def = installed.definition
            val matches =
                installed.latest.version == row.version &&
                    def.shape.type.wire == row.type &&
                    def.shape.unit == row.unit &&
                    def.change.owner.wire == row.owner &&
                    def.change.via.wire == row.changeVia
            if (!matches) problems += "descriptor mismatch for $key"
            if (row.reason.isBlank()) problems += "missing reason for $key"
        }
    }

    private fun compareSpecs(
        invByKey: Map<String, InventoryRow>,
        specByKey: Map<String, ProductionRunningValues.Spec>,
        problems: MutableList<String>,
    ) {
        val approvedInInventory =
            invByKey.values
                .filter { it.decision != "masked" }
                .map { it.key }
                .toSet()
        if (specByKey.keys != approvedInInventory) {
            problems += "spec keys differ from inventory approvals: " +
                "extra=${(specByKey.keys - approvedInInventory).sorted()}, " +
                "missing=${(approvedInInventory - specByKey.keys).sorted()}"
        }
        for ((key, spec) in specByKey) {
            val row = invByKey[key] ?: continue
            val matches =
                spec.decision.wire == row.decision &&
                    spec.identity.version == row.version &&
                    spec.identity.type.wire == row.type &&
                    spec.identity.unit == row.unit &&
                    spec.identity.owner.wire == row.owner &&
                    spec.identity.changeVia.wire == row.changeVia
            if (!matches) problems += "production spec identity mismatch for $key"
        }
    }

    private fun loadInventory(): List<InventoryRow> {
        val text =
            checkNotNull(javaClass.getResourceAsStream("/configuration/running-values-inventory.tsv"))
                .bufferedReader()
                .readText()
        return text
            .lineSequence()
            .drop(1)
            .filter { it.isNotBlank() }
            .map { line ->
                val parts = line.split('\t')
                require(parts.size == COLUMNS) { "malformed inventory row: $line" }
                InventoryRow(
                    key = parts[0],
                    version = parts[1].toInt(),
                    type = parts[2],
                    unit = parts[3].takeUnless { it == "-" },
                    owner = parts[4],
                    changeVia = parts[5],
                    decision = parts[6],
                    reason = parts[7],
                )
            }.toList()
    }

    private companion object {
        const val COLUMNS = 8
        const val EXPECTED_TOTAL = 350
        const val EXPECTED_VALUE_COUNT = 19
        const val EXPECTED_MASKED_COUNT = 331
        const val EXPECTED_LIST_PATTERNS = 15
        const val EXPECTED_MAP_PATTERNS = 10
    }
}
