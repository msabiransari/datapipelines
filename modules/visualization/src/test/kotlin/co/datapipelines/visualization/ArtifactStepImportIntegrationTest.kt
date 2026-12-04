package co.datapipelines.visualization

import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.VisualizationTestDb.AUTHOR
import co.datapipelines.visualization.VisualizationTestDb.OTHER_WORKSPACE
import co.datapipelines.visualization.VisualizationTestDb.WORKSPACE
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * #523 (promotion-tree-walk R7.2, R7.4, O13, R10) — the artifact families' step entry ([ArtifactStepImport]) over the
 * visualization repository against the real schema: the hash proven or refused, ONE name per artifact, the row created
 * with no pointer, RELEASED versions landed at their exact numbers (a taken number is the family's `version_taken`), the
 * pointer set once, and the stored-release reads ([ArtifactRepository.findStoredReleases], `findReleasedVersions`).
 */
class ArtifactStepImportIntegrationTest {
    private lateinit var h: LifecycleHarness
    private lateinit var step: ArtifactStepImport<VisualizationBody>

    @BeforeEach
    fun reset() {
        VisualizationTestDb.reset()
        h = LifecycleHarness()
        step = ArtifactStepImport(h.visualizationRepository)
    }

    private val codes get() = h.visualizationRepository.kind.codes

    private fun body(name: String = DocumentFixtures.VISUALIZATION_NAME) = h.visualizationDocument(name).body

    @Test
    fun `the hash - this deployment's own is answered, a missing or different one is refused with its reason`() {
        val actual = h.visualizationRepository.computeBodyHash(body())

        step.stepHash(body(), actual) shouldBe actual
        shouldThrow<DatapipelinesException> { step.stepHash(body(), null) }.details["reason"] shouldBe "body_hash_missing"
        shouldThrow<DatapipelinesException> { step.stepHash(body(), "not-the-hash") }.details["reason"] shouldBe "hash_mismatch"
    }

    @Test
    fun `one name per artifact - a second name, a stored artifact's other name and a name another one holds are refused`() {
        val stored = h.createVisualization().record
        val fresh = UUID.randomUUID()

        step.checkStepName(WORKSPACE, fresh, listOf("finance/visualizations/new_one"))
        step.checkStepName(WORKSPACE, stored.id, listOf(DocumentFixtures.VISUALIZATION_NAME))
        shouldThrow<ArtifactValidationException> { step.checkStepName(WORKSPACE, fresh, listOf("finance/a", "finance/b")) }
        shouldThrow<ArtifactValidationException> { step.checkStepName(WORKSPACE, stored.id, listOf("finance/visualizations/other")) }
        shouldThrow<DatapipelinesException> { step.checkStepName(WORKSPACE, fresh, listOf(DocumentFixtures.VISUALIZATION_NAME)) }
            .code shouldBe codes.nameTaken
    }

    @Test
    fun `a step lands the row without a pointer, versions at their exact numbers, a taken number, then the pointer once`() {
        val id = UUID.randomUUID()
        val name = "finance/visualizations/stepped"
        val releasedAt = Instant.parse("2026-11-30T10:15:30Z")
        step.prepareStepRow(WORKSPACE, id, name, body(name), AUTHOR)

        step.landStep(WORKSPACE, id, 1, body(name), releasedAt, AUTHOR)
        step.landStep(WORKSPACE, id, 3, body(name), null, AUTHOR)
        val taken = shouldThrow<DatapipelinesException> { step.landStep(WORKSPACE, id, 3, body(name), null, AUTHOR) }
        taken.code shouldBe codes.versionConflict
        taken.details["reason"] shouldBe "version_taken"
        val unpointed = h.visualizationRepository.findStoredReleases(WORKSPACE).single()
        unpointed.pointer shouldBe StoredReleaseRow.POINTER_NONE

        step.setStepPointer(WORKSPACE, id, 3) shouldBe true
        step.setStepPointer(WORKSPACE, id, 1) shouldBe false

        h.visualizationRepository.findReleasedVersions(WORKSPACE, id).map { it.version } shouldContainExactly listOf(1, 3)
        h.visualizationRepository.findStoredReleases(WORKSPACE).single().let {
            it.id shouldBe id.toString()
            it.name shouldBe name
            it.newestVersion shouldBe 3
            it.pointer shouldBe StoredReleaseRow.POINTER_RELEASE
            it.currentVersion shouldBe 3
        }
        h.visualizationRepository.findStoredReleases(OTHER_WORKSPACE).shouldBeEmpty()
    }

    @Test
    fun `a never-released draft is no stored release, and its numbers list nothing`() {
        val draft = h.createVisualization().record

        h.visualizationRepository.findStoredReleases(WORKSPACE).shouldBeEmpty()
        h.visualizationRepository.findReleasedVersions(WORKSPACE, draft.id).shouldBeEmpty()
    }
}
