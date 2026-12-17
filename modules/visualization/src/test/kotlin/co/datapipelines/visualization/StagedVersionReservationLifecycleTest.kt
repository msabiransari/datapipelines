package co.datapipelines.visualization

import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.VisualizationTestDb.AUTHOR
import co.datapipelines.visualization.VisualizationTestDb.WORKSPACE
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * A visualization writer refused by the staged-version reservation leaves the metadata database exactly as it was
 * (#1291 B(e)); the dashboard twin is [StagedVersionReservationDashboardLifecycleTest]. Every case ends with the same
 * call and the reservation lifted, read the same way, so its "nothing changed" is known to be able to fail.
 */
class StagedVersionReservationLifecycleTest {
    private val reservation = RecordingRefusingReservation()
    private val ids = RecordingIds()
    private val h = LifecycleHarness(stagedReservation = reservation, newId = ids)
    private val reads = ArtifactStateReads(h.visualizationRepository, h.jdbc, WORKSPACE)

    @BeforeEach
    fun clean() {
        VisualizationTestDb.reset()
    }

    @Test
    fun `Be1 visualization create refused for a held name stores nothing`() {
        val doc = h.visualizationDocument()
        reads.byName(doc.name) shouldBe null
        reads.indexRows() shouldBe 0

        reservation.refuseName = true
        shouldThrow<DatapipelinesException> { create(doc) }.code shouldBe NAME_RESERVED
        reservation.nameCalls shouldBe listOf(NameCall(FAMILY, doc.name, null))
        reservation.versionCalls.shouldBeEmpty()

        reads.byName(doc.name) shouldBe null
        reads.indexRows() shouldBe 0

        reservation.reset()
        ids.issued.clear()
        create(doc)
        reads.byName(doc.name)?.id shouldBe ids.issued.single()
        reads.indexRows() shouldBe 1
    }

    @Test
    fun `Be2 visualization create refused for a held version rolls its inserted rows back`() {
        val doc = h.visualizationDocument()
        reads.byName(doc.name) shouldBe null
        reads.indexRows() shouldBe 0

        val inTransaction = mutableListOf<ArtifactState>()
        reservation.refuseVersionAction = "create"
        reservation.onVersionCheck = { inTransaction += reads.state(ids.issued.single()) }
        ids.issued.clear()
        shouldThrow<DatapipelinesException> { create(doc) }.code shouldBe VERSION_RESERVED
        val refusedId = ids.issued.single()
        reservation.versionCalls shouldBe listOf(VersionCall(FAMILY, listOf(refusedId.toString()), 1, "create"))

        val seen = inTransaction.single()
        seen.record.shouldNotBeNull().name shouldBe doc.name
        seen.versions.map { it.version to it.status } shouldBe listOf(1 to PipelineVersionStatus.DRAFT)
        assertAbsent(refusedId)
        reads.byName(doc.name) shouldBe null

        reservation.reset()
        ids.issued.clear()
        create(doc)
        val createdId = ids.issued.single()
        reads.state(createdId).record.shouldNotBeNull()
        reads.versionRows(createdId) shouldBe 1
        reads.byName(doc.name)?.id shouldBe createdId
    }

    @Test
    fun `Be3 visualization save refused for a held version rolls its draft back`() {
        val released = createReleased()
        val id = released.record.id
        val before = reads.state(id)
        before.record.shouldNotBeNull().currentVersion shouldBe 1
        before.versions.map { it.version to it.status } shouldBe listOf(1 to PipelineVersionStatus.RELEASED)

        val inTransaction = mutableListOf<ArtifactVersionDetail?>()
        reservation.reset()
        reservation.refuseVersionAction = "save"
        reservation.onVersionCheck = { inTransaction += h.visualizationRepository.findVersionDetail(WORKSPACE, id, 2) }
        shouldThrow<DatapipelinesException> { save(id, released.detail.bodyHash) }.code shouldBe VERSION_RESERVED
        reservation.versionCalls shouldBe listOf(VersionCall(FAMILY, listOf(id.toString()), 2, "save"))

        inTransaction.single().shouldNotBeNull().status shouldBe PipelineVersionStatus.DRAFT
        reads.state(id) shouldBe before
        h.visualizations.listVersions(WORKSPACE, ReadLens.Everything, id).map { it.version } shouldBe listOf(1)
        val working = h.visualizations.findWorking(WORKSPACE, ReadLens.Everything, id).shouldNotBeNull()
        working.record.currentVersion shouldBe 1

        reservation.reset()
        save(id, released.detail.bodyHash)
        reads.state(id).versions.map { it.version to it.status } shouldBe
            listOf(2 to PipelineVersionStatus.DRAFT, 1 to PipelineVersionStatus.RELEASED)
    }

    @Test
    fun `Be4 visualization restore refused for a held version leaves it discarded`() {
        val id = createReleased().record.id
        h.visualizations.discardVersion(WORKSPACE, id, 1, AUTHOR)
        val before = reads.state(id)
        before.record.shouldNotBeNull().currentVersion shouldBe null
        before.versions.map { it.version to it.status } shouldBe listOf(1 to PipelineVersionStatus.DISCARDED)

        reservation.reset()
        reservation.refuseVersionAction = "restore"
        shouldThrow<DatapipelinesException> {
            h.visualizations.restoreVersion(WORKSPACE, id, 1)
        }.code shouldBe VERSION_RESERVED
        reservation.versionCalls shouldBe listOf(VersionCall(FAMILY, listOf(id.toString()), 1, "restore"))

        val after = reads.state(id)
        after shouldBe before
        after.record.shouldNotBeNull().currentVersion shouldBe null
        after.versions.map { it.version to it.status } shouldBe listOf(1 to PipelineVersionStatus.DISCARDED)

        reservation.reset()
        h.visualizations.restoreVersion(WORKSPACE, id, 1)
        val restored = reads.state(id)
        restored.record.shouldNotBeNull().currentVersion shouldBe 1
        restored.versions.map { it.version to it.status } shouldBe listOf(1 to PipelineVersionStatus.RELEASED)
    }

    @Test
    fun `Be5 visualization switch refused for a held version keeps the pointer`() {
        val first = createReleased()
        val id = first.record.id
        val draft = save(id, first.detail.bodyHash).version
        h.visualizations.release(WORKSPACE, id, draft.detail.bodyHash, AUTHOR)
        val before = reads.state(id)
        before.record.shouldNotBeNull().currentVersion shouldBe 2
        before.versions.map { it.version to it.status } shouldBe
            listOf(2 to PipelineVersionStatus.RELEASED, 1 to PipelineVersionStatus.RELEASED)

        reservation.reset()
        reservation.refuseVersionAction = "switch"
        shouldThrow<DatapipelinesException> {
            h.visualizations.switchCurrent(WORKSPACE, id, 1)
        }.code shouldBe VERSION_RESERVED
        reservation.versionCalls shouldBe listOf(VersionCall(FAMILY, listOf(id.toString()), 1, "switch"))

        val after = reads.state(id)
        after shouldBe before
        after.record.shouldNotBeNull().currentVersion shouldBe 2

        reservation.reset()
        h.visualizations.switchCurrent(WORKSPACE, id, 1).pointer shouldBe PointerMove(before = 2, after = 1)
        reads
            .state(id)
            .record
            .shouldNotBeNull()
            .currentVersion shouldBe 1
    }

    @Test
    fun `Be6 visualization import of a new identity refused for a held version stores nothing`() {
        val existingId = createReleased().record.id
        val existing = reads.state(existingId)
        existing.record.shouldNotBeNull().currentVersion shouldBe 1
        existing.versions.map { it.version to it.status } shouldBe listOf(1 to PipelineVersionStatus.RELEASED)
        val importId = UUID.randomUUID()
        val export = exportOf(importId, version = 4, h.visualizationDocument(name = "finance/visualizations/imported_rev"))
        assertAbsent(importId)
        reads.byName(export.name) shouldBe null

        reservation.reset()
        reservation.refuseVersionAction = "import"
        shouldThrow<DatapipelinesException> { h.visualizations.import(WORKSPACE, export, AUTHOR) }.code shouldBe VERSION_RESERVED
        reservation.nameCalls shouldBe listOf(NameCall(FAMILY, export.name, listOf(importId.toString())))
        reservation.versionCalls shouldBe listOf(VersionCall(FAMILY, listOf(importId.toString()), 4, "import"))

        assertAbsent(importId)
        reads.byName(export.name) shouldBe null
        reads.state(existingId) shouldBe existing

        reservation.reset()
        h.visualizations.import(WORKSPACE, export, AUTHOR).created shouldBe true
        val imported = reads.state(importId)
        imported.record.shouldNotBeNull().currentVersion shouldBe 4
        imported.versions.map { it.version to it.status } shouldBe listOf(4 to PipelineVersionStatus.RELEASED)
        reads.versionRows(importId) shouldBe 1
        reads.byName(export.name)?.id shouldBe importId
        reads.state(existingId) shouldBe existing
    }

    @Test
    fun `Be7 visualization import onto an existing identity refused for a held version leaves it unchanged`() {
        val id = createReleased().record.id
        val before = reads.state(id)
        before.record.shouldNotBeNull().currentVersion shouldBe 1
        before.versions.map { it.version to it.status } shouldBe listOf(1 to PipelineVersionStatus.RELEASED)
        val export = exportOf(id, version = 2, editedDocument())

        reservation.reset()
        reservation.refuseVersionAction = "import"
        shouldThrow<DatapipelinesException> { h.visualizations.import(WORKSPACE, export, AUTHOR) }.code shouldBe VERSION_RESERVED
        reservation.versionCalls shouldBe listOf(VersionCall(FAMILY, listOf(id.toString()), 2, "import"))

        reads.state(id) shouldBe before

        reservation.reset()
        val answer = h.visualizations.import(WORKSPACE, export, AUTHOR)
        answer.created shouldBe false
        answer.unchanged shouldBe false
        val imported = reads.state(id)
        imported.record.shouldNotBeNull().currentVersion shouldBe 1
        imported.versions.map { it.version to it.status } shouldBe
            listOf(2 to PipelineVersionStatus.RELEASED, 1 to PipelineVersionStatus.RELEASED)
    }

    /** No index row at [id], and no version row either — counted apart from the index row the repository joins through. */
    private fun assertAbsent(id: UUID) {
        reads.state(id).record shouldBe null
        reads.versionRows(id) shouldBe 0
    }

    private fun create(doc: VisualizationDocument): VisualizationSaved = h.visualizations.create(WORKSPACE, doc, AUTHOR, WriteSurface.MCP)

    private fun createReleased(): ArtifactVersion<VisualizationBody> {
        val created = h.createVisualization()
        return h.visualizations.release(WORKSPACE, created.record.id, created.detail.bodyHash, AUTHOR).version
    }

    private fun editedDocument(): VisualizationDocument = h.visualizationDocument { it.put("display_name", "Updated Revenue") }

    private fun save(
        id: UUID,
        expectedHash: String,
    ): VisualizationSaved = h.visualizations.write(WORKSPACE, id, editedDocument(), expectedHash, AUTHOR, WriteSurface.MCP)

    private fun exportOf(
        id: UUID,
        version: Int,
        document: VisualizationDocument,
    ): ArtifactExport<VisualizationBody> {
        val body = h.visualizations.validateForImport(WORKSPACE, document).body
        return ArtifactExport(
            id = id,
            name = document.name,
            version = version,
            bodyHash = h.visualizationRepository.computeBodyHash(body),
            releasedAt = Instant.now(),
            body = body,
        )
    }

    private companion object {
        const val FAMILY = "visualization"
    }
}
