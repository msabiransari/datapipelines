package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.release.StoredReleaseRow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * [PromotableView] — the listing rule R2a (promotion-tree-walk, #523 §E), the same for the five families: X is a row
 * when N(X) > T(X) and X's SOURCE pointer names a release. N, the name and the identity come from the source
 * projection; T is the target's highest stored RELEASED number for the same `id` (0 when it has no row). No pointer
 * number and no hash is compared with anything.
 */
class PromotableViewTest {
    @Test
    fun `per family - N above T is listed, N equal to T is not, equal content at a higher number is listed`() {
        FAMILIES.forEach { family ->
            withClue(family.wire) {
                val source =
                    listOf(
                        row("$family/newer", "id-newer", 3, "h-new"),
                        row("$family/equal", "id-equal", 2, "h-equal"),
                        row("$family/same_content", "id-same", 4, "h-shared"),
                        row("$family/absent_there", "id-absent", 1, "h-absent"),
                    )
                val target =
                    listOf(
                        stored("id-newer", "$family/newer", 2, "h-old"),
                        stored("id-equal", "$family/equal", 2, "h-equal"),
                        stored("id-same", "$family/same_content", 3, "h-shared"),
                    )

                val rows = PromotableView.rowsOf(family, source, inventory(family, target))

                rows.map { it.name } shouldContainExactly listOf("$family/absent_there", "$family/newer", "$family/same_content")
                rows.map { it.targetVersion } shouldContainExactly listOf(0, 2, 3)
                rows.map { it.localVersion } shouldContainExactly listOf(1, 3, 4)
            }
        }
    }

    @Test
    fun `per family - a source pointer on a draft and an object with no pointer are never rows`() {
        FAMILIES.forEach { family ->
            withClue(family.wire) {
                val source =
                    listOf(
                        row("$family/draft_pointer", "id-draft", 3, "h", pointer = StoredReleaseRow.POINTER_OTHER),
                        row("$family/no_pointer", "id-none", 2, "h", pointer = StoredReleaseRow.POINTER_NONE, current = null),
                    )

                PromotableView.rowsOf(family, source, inventory(family, emptyList())) shouldBe emptyList()
            }
        }
    }

    @Test
    fun `per family - the target row is matched by id when the names differ, and another id's row hides nothing`() {
        FAMILIES.forEach { family ->
            withClue(family.wire) {
                val source =
                    listOf(
                        row("$family/renamed_here", "id-renamed", 2, "h2"),
                        row("$family/shared_name", "id-mine", 1, "h1"),
                    )
                val target =
                    listOf(
                        // A26: the same id under its old name — T is 2, so the row is not newer.
                        stored("id-renamed", "$family/old_name", 2, "h2"),
                        // Another object of the same name at 9: it does not hide this one.
                        stored("id-theirs", "$family/shared_name", 9, "h9"),
                    )

                val rows = PromotableView.rowsOf(family, source, inventory(family, target))

                rows.map { it.name } shouldContainExactly listOf("$family/shared_name")
                rows.single().targetVersion shouldBe 0
                rows.single().id shouldBe "id-mine"
            }
        }
    }

    @Test
    fun `the three-state case - N 5 against T 0, T 2 and T 5 with no pointer there - listed, listed, not listed`() {
        val source = listOf(row("acme/p", "id-p", 5, "h5"))
        val against = { target: List<PromotionWire.StoredRelease> ->
            PromotableView.rowsOf(FamilyKey.PIPELINE, source, inventory(FamilyKey.PIPELINE, target)).map { it.name }
        }

        against(emptyList()) shouldContainExactly listOf("acme/p")
        against(listOf(stored("id-p", "acme/p", 2, "h2", pointer = PromotionWire.Pointer.NONE, current = null))) shouldContainExactly
            listOf("acme/p")
        against(listOf(stored("id-p", "acme/p", 5, "h5", pointer = PromotionWire.Pointer.NONE, current = null))) shouldBe emptyList()
    }

    @Test
    fun `the control - the same T 2 and T 5 with the pointer on a release give the same answers, whatever is served`() {
        val source = listOf(row("acme/p", "id-p", 5, "h5"))
        val against = { target: List<PromotionWire.StoredRelease> ->
            PromotableView.rowsOf(FamilyKey.PIPELINE, source, inventory(FamilyKey.PIPELINE, target)).map { it.name }
        }

        against(listOf(stored("id-p", "acme/p", 2, "h2", current = 1))) shouldContainExactly listOf("acme/p")
        against(listOf(stored("id-p", "acme/p", 5, "h5", current = 2))) shouldBe emptyList()
    }

    @Test
    fun `the view's lenses and rows are its five families' rows, and the template id is its name`() {
        val projection =
            PromotionStoredReleases.Projection(
                templates = listOf(row("acme/sql/t", "acme/sql/t", 2, "ht")),
                parameterSets = listOf(row("acme/sets/s", "id-s", 1, "hs")),
                pipelines = listOf(row("acme/p", "id-p", 3, "hp"), row("acme/draft", "id-d", 1, "hd", StoredReleaseRow.POINTER_OTHER)),
                visualizations = listOf(row("acme/viz/v", "id-v", 1, "hv")),
                dashboards = listOf(row("acme/dash/d", "id-dd", 1, "hdd")),
            )
        val view = PromotableView.of(projection, PromotionWire.Inventory("uat", false, "acme", promotionSteps = 1, storedReleases = EMPTY))

        view.pipelineLens.admits("acme/p") shouldBe true
        view.pipelineLens.admits("acme/draft") shouldBe false
        view.templateLens.admits("acme/sql/t") shouldBe true
        view.parameterSetLens.admits("acme/sets/s") shouldBe true
        view.visualizationsLens.admits("acme/viz/v") shouldBe true
        view.dashboardsLens.admits("acme/dash/d") shouldBe true
        view.examinedPipelines shouldBe 2
        view.rows(FamilyKey.TEMPLATE).single().id shouldBe "acme/sql/t"
        view.rows(FamilyKey.DASHBOARD).single().id shouldBe "id-dd"
    }

    /** An empty workspace is a legal input (r8 D45, base line 14): no row and no lens name on any family, nothing examined. */
    @Test
    fun `an empty workspace is a legal input - no row on any family and nothing examined`() {
        val projection = PromotionStoredReleases.Projection(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

        val view = PromotableView.of(projection, PromotionWire.Inventory("uat", false, "acme", promotionSteps = 1, storedReleases = EMPTY))

        PromotionFamilies.RANKED.forEach { family -> view.rows(family) shouldBe emptyList() }
        view.pipelineLens.admits("acme/p") shouldBe false
        view.examinedPipelines shouldBe 0
    }

    private fun row(
        name: String,
        id: String,
        newest: Int,
        hash: String,
        pointer: String = StoredReleaseRow.POINTER_RELEASE,
        current: Int? = newest,
    ) = StoredReleaseRow(id, name, name.substringAfterLast('/'), newest, hash, pointer, current)

    private fun stored(
        id: String,
        name: String,
        newest: Int,
        hash: String,
        pointer: String = PromotionWire.Pointer.RELEASE,
        current: Int? = newest,
    ) = PromotionWire.StoredRelease(id, name, newest, hash, pointer, current)

    private fun inventory(
        family: FamilyKey,
        rows: List<PromotionWire.StoredRelease>,
    ) = PromotionWire.Inventory(
        "uat",
        false,
        "acme",
        promotionSteps = 1,
        storedReleases =
            EMPTY.copy(
                templates = if (family == FamilyKey.TEMPLATE) rows else emptyList(),
                parameterSets = if (family == FamilyKey.PARAMETER_SET) rows else emptyList(),
                pipelines = if (family == FamilyKey.PIPELINE) rows else emptyList(),
                visualizations = if (family == FamilyKey.VISUALIZATION) rows else emptyList(),
                dashboards = if (family == FamilyKey.DASHBOARD) rows else emptyList(),
            ),
    )

    private companion object {
        val FAMILIES = PromotionFamilies.RANKED

        val EMPTY = PromotionWire.StoredReleases(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
    }
}
