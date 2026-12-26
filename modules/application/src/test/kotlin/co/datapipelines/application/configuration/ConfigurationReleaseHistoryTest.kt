package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.CatalogFixture.WindowAdapter
import co.datapipelines.application.configuration.CatalogFixture.once
import co.datapipelines.application.configuration.CatalogProblem.Code
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** The release check: what a build ships must extend what was published, entry for entry. */
class ConfigurationReleaseHistoryTest {
    @Test
    fun publishedHistory() {
        val committed = checkNotNull(javaClass.getResourceAsStream("/configuration/previous-published-settings.yml")).use { it.readBytes() }
        val packaged = SettingsCatalogLoader(CatalogFixture.packagedAdapters).loadPackaged()
        packaged.releases.isNotEmpty() shouldBe true
        historyProblems(SettingsCatalogLoader.loadPublished(committed), packaged) shouldBe emptyList()

        val published = published(managed(A), managed(B))
        historyProblems(published, candidate(managed(A), managed(B))) shouldBe emptyList()
        historyProblems(published, candidate(managed(A).once("Counts drafts", "Counts Drafts"), managed(B))) shouldBe
            listOf("altered_entry:$A")
        historyProblems(published, candidate(managed(B), adapters = listOf(B))) shouldBe listOf("removed:$A")
        historyProblems(
            published(managed(A), value(A, 2, 9), managed(B)),
            candidate(managed(A), managed(B), value(B, 2, 9)),
        ) shouldBe listOf("mixed_history")
        historyProblems(published, candidate(managed(A), managed(B), managed(C), adapters = listOf(A, B, C))) shouldBe listOf("unseeded:$C")
    }

    @Test
    fun publishedHistoryStepRulesRefuseTheFileItself() {
        val skipped = arrayOf(managed(A), value(A, 3, 9))
        val lowered = arrayOf(managed(A).once("minimum_reader_version: 1", "minimum_reader_version: 2"), value(A, 2, 9))
        for (steps in listOf(skipped, lowered)) {
            shouldThrow<SettingsCatalogException> { candidate(*steps, adapters = listOf(A)) }.problems.map { it.code } shouldBe
                listOf(Code.VERSION_SEQUENCE)
            shouldThrow<SettingsCatalogException> { published(*steps) }.problems.map { it.code } shouldBe listOf(Code.VERSION_SEQUENCE)
        }
    }

    @Test
    fun publishedHistoryAcceptsAnAddedEditableKey() {
        val published = published(managed(A))
        val seeded = managed(B, seed = 7)
        historyProblems(published, candidate(managed(A), seeded)) shouldBe emptyList()
        historyProblems(published, candidate(managed(A).once("Counts drafts", "counts drafts"), seeded)) shouldBe listOf("altered_entry:$A")
        val missing = shouldThrow<SettingsCatalogException> { candidate(managed(A), seeded, adapters = listOf(A)) }.problems.single()
        (missing.code to missing.where) shouldBe (Code.MISSING_ADAPTER to B)
    }

    @Test
    fun publishedHistoryAcceptsASettingThatStopsBeingEditable() {
        val suspended =
            managed(B)
                .once("version: 1\n    policy: BOTH", "version: 2\n    policy: DEFINITION_ONLY")
                .once("change_via: configuration", "change_via: deployment")
                .once("apply_mode: next_request", "apply_mode: restart\n    instructions: This setting is suspended.")
        historyProblems(
            published(managed(A), managed(B)),
            candidate(managed(A), managed(B), suspended, adapters = listOf(A)),
        ) shouldBe emptyList()
    }

    private fun published(vararg entries: String): SettingsCatalog = SettingsCatalogLoader.loadPublished(text(*entries))

    private fun candidate(
        vararg entries: String,
        adapters: List<String> = listOf(A, B),
    ): SettingsCatalog = SettingsCatalogLoader(SettingsAdapterRegistry(adapters.map(::WindowAdapter))).load(text(*entries))

    private fun text(vararg entries: String): ByteArray = "settings:\n${entries.joinToString("\n\n")}\n".toByteArray()

    private fun managed(
        key: String,
        seed: Int? = null,
    ): String =
        "  - key: $key\n" +
            engineCatalogText
                .substringAfter("  - key: $WINDOW\n")
                .substringBefore("\n\n")
                .once("    value: 6\n", seed?.let { "    value: $it\n" }.orEmpty())
                .once("[$WINDOW_ALIAS]", "[]")

    private fun value(
        key: String,
        version: Int,
        value: Int,
    ): String = "  - {key: $key, version: $version, policy: VALUE_ONLY, minimum_reader_version: 1, value: $value}"

    private companion object {
        const val A = "test.history-a"
        const val B = "test.history-b"
        const val C = "test.history-c"
    }
}

/** Why [candidate] may not follow [published], or nothing. An empty baseline means no installation exists to be seeded. */
private fun historyProblems(
    published: SettingsCatalog,
    candidate: SettingsCatalog,
): List<String> =
    when (val relation = compareHistories(published, candidate)) {
        is HistoryRelation.Incoherent -> {
            relation.problems.map { "${it.reason.wire}:${it.key}" }
        }

        HistoryRelation.Mixed, HistoryRelation.InstalledAhead -> {
            val removed = published.settings.map { it.definition.key }.filter { candidate.find(it) == null }
            removed.map { "removed:$it" }.ifEmpty { listOf(if (relation == HistoryRelation.Mixed) "mixed_history" else "incompatible") }
        }

        is HistoryRelation.ShippedAhead -> {
            val managed = published.managedSettings().mapTo(mutableSetOf()) { it.definition.key }
            relation.pending
                .filter { published.releases.isNotEmpty() && it.definition?.managed == true && managed.add(it.key) && it.value == null }
                .map { "unseeded:${it.key}" }
        }

        HistoryRelation.Equal -> {
            emptyList()
        }
    }
