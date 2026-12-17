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
 * A dashboard writer refused by the staged-version reservation leaves the metadata database exactly as it was
 * (#1291 B(e)); the visualization twin is [StagedVersionReservationLifecycleTest]. Every case ends with the same call
 * and the reservation lifted, read the same way, so its "nothing changed" is known to be able to fail. Each case
 * starts with the released visualization the dashboards pin already stored.
 */
class StagedVersionReservationDashboardLifecycleTest {
    private val reservation = RecordingRefusingReservation()
    private val ids = RecordingIds()
    private val h = LifecycleHarness(stagedReservation = reservation, newId = ids)
    private val reads = ArtifactStateReads(h.dashboardRepository, h.jdbc, WORKSPACE)

    @BeforeEach
    fun clean() {
        VisualizationTestDb.reset()
        val pinned = h.createVisualization()
        h.visualizations.release(WORKSPACE, pinned.record.id, pinned.detail.bodyHash, AUTHOR)
        reservation.reset()
    }

    @Test
    fun `Be1 dashboard create refused for a held name stores nothing`() {
        val doc = h.dashboardDocument(visualizationVersion = 1)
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
    fun `Be2 dashboard create refused for a held version rolls its inserted rows back`() {
        val doc = h.dashboardDocument(visualizationVersion = 1)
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
    fun `Be3 dashboard save refused for a held version rolls its draft back`() {
        val released = createReleased()
        val id = released.record.id
        val before = reads.state(id)
        before.record.shouldNotBeNull().currentVersion shouldBe 1
        before.versions.map { it.version to it.status } shouldBe listOf(1 to PipelineVersionStatus.RELEASED)

        val inTransaction = mutableListOf<ArtifactVersionDetail?>()
        reservation.reset()
        reservation.refuseVersionAction = "save"
        reservation.onVersionCheck = { inTransaction += h.dashboardRepository.findVersionDetail(WORKSPACE, id, 2) }
        shouldThrow<DatapipelinesException> { save(id, released.detail.bodyHash) }.code shouldBe VERSION_RESERVED
        reservation.versionCalls shouldBe listOf(VersionCall(FAMILY, listOf(id.toString()), 2, "save"))

        inTransaction.single().shouldNotBeNull().status shouldBe PipelineVersionStatus.DRAFT
        reads.state(id) shouldBe before
        h.dashboards.listVersions(WORKSPACE, ReadLens.Everything, id).map { it.version } shouldBe listOf(1)
        val working = h.dashboards.findWorking(WORKSPACE, ReadLens.Everything, id).shouldNotBeNull()
        working.record.currentVersion shouldBe 1

        reservation.reset()
        save(id, released.detail.bodyHash)
        reads.state(id).versions.map { it.version to it.status } shouldBe
            listOf(2 to PipelineVersionStatus.DRAFT, 1 to PipelineVersionStatus.RELEASED)
    }

    @Test
    fun `Be4 dashboard restore refused for a held version leaves it discarded`() {
        val id = createReleased().record.id
        h.dashboards.discardVersion(WORKSPACE, id, 1, AUTHOR)
        val before = reads.state(id)
        before.record.shouldNotBeNull().currentVersion shouldBe null
        before.versions.map { it.version to it.status } shouldBe listOf(1 to PipelineVersionStatus.DISCARDED)

        reservation.reset()
        reservation.refuseVersionAction = "restore"
        shouldThrow<DatapipelinesException> {
            h.dashboards.restoreVersion(WORKSPACE, id, 1)
        }.code shouldBe VERSION_RESERVED
        reservation.versionCalls shouldBe listOf(VersionCall(FAMILY, listOf(id.toString()), 1, "restore"))

        val after = reads.state(id)
        after shouldBe before
        after.record.shouldNotBeNull().currentVersion shouldBe null
        after.versions.map { it.version to it.status } shouldBe listOf(1 to PipelineVersionStatus.DISCARDED)

        reservation.reset()
        h.dashboards.restoreVersion(WORKSPACE, id, 1)
        val restored = reads.state(id)
        restored.record.shouldNotBeNull().currentVersion shouldBe 1
        restored.versions.map { it.version to it.status } shouldBe listOf(1 to PipelineVersionStatus.RELEASED)
    }

    @Test
    fun `Be5 dashboard switch refused for a held version keeps the pointer`() {
        val first = createReleased()
        val id = first.record.id
        val draft = save(id, first.detail.bodyHash)
        h.dashboards.release(WORKSPACE, id, draft.detail.bodyHash, AUTHOR)
        val before = reads.state(id)
        before.record.shouldNotBeNull().currentVersion shouldBe 2
        before.versions.map { it.version to it.status } shouldBe
            listOf(2 to PipelineVersionStatus.RELEASED, 1 to PipelineVersionStatus.RELEASED)

        reservation.reset()
        reservation.refuseVersionAction = "switch"
        shouldThrow<DatapipelinesException> {
            h.dashboards.switchCurrent(WORKSPACE, id, 1)
        }.code shouldBe VERSION_RESERVED
        reservation.versionCalls shouldBe listOf(VersionCall(FAMILY, listOf(id.toString()), 1, "switch"))

        val after = reads.state(id)
        after shouldBe before
        after.record.shouldNotBeNull().currentVersion shouldBe 2

        reservation.reset()
        h.dashboards.switchCurrent(WORKSPACE, id, 1).pointer shouldBe PointerMove(before = 2, after = 1)
        reads
            .state(id)
            .record
            .shouldNotBeNull()
            .currentVersion shouldBe 1
    }

    @Test
    fun `Be6 dashboard import of a new identity refused for a held version stores nothing`() {
        val existingId = createReleased().record.id
        val existing = reads.state(existingId)
        existing.record.shouldNotBeNull().currentVersion shouldBe 1
        existing.versions.map { it.version to it.status } shouldBe listOf(1 to PipelineVersionStatus.RELEASED)
        val importId = UUID.randomUUID()
        val importDoc = h.dashboardDocument(visualizationVersion = 1, name = "finance/dashboards/imported_dash")
        val export = exportOf(importId, version = 4, importDoc)
        assertAbsent(importId)
        reads.byName(export.name) shouldBe null

        reservation.reset()
        reservation.refuseVersionAction = "import"
        shouldThrow<DatapipelinesException> { h.dashboards.import(WORKSPACE, export, AUTHOR) }.code shouldBe VERSION_RESERVED
        reservation.nameCalls shouldBe listOf(NameCall(FAMILY, export.name, listOf(importId.toString())))
        reservation.versionCalls shouldBe listOf(VersionCall(FAMILY, listOf(importId.toString()), 4, "import"))

        assertAbsent(importId)
        reads.byName(export.name) shouldBe null
        reads.state(existingId) shouldBe existing

        reservation.reset()
        h.dashboards.import(WORKSPACE, export, AUTHOR).created shouldBe true
        val imported = reads.state(importId)
        imported.record.shouldNotBeNull().currentVersion shouldBe 4
        imported.versions.map { it.version to it.status } shouldBe listOf(4 to PipelineVersionStatus.RELEASED)
        reads.versionRows(importId) shouldBe 1
        reads.byName(export.name)?.id shouldBe importId
        reads.state(existingId) shouldBe existing
    }

    @Test
    fun `Be7 dashboard import onto an existing identity refused for a held version leaves it unchanged`() {
        val id = createReleased().record.id
        val before = reads.state(id)
        before.record.shouldNotBeNull().currentVersion shouldBe 1
        before.versions.map { it.version to it.status } shouldBe listOf(1 to PipelineVersionStatus.RELEASED)
        val export = exportOf(id, version = 2, editedDocument())

        reservation.reset()
        reservation.refuseVersionAction = "import"
        shouldThrow<DatapipelinesException> { h.dashboards.import(WORKSPACE, export, AUTHOR) }.code shouldBe VERSION_RESERVED
        reservation.versionCalls shouldBe listOf(VersionCall(FAMILY, listOf(id.toString()), 2, "import"))

        reads.state(id) shouldBe before

        reservation.reset()
        val answer = h.dashboards.import(WORKSPACE, export, AUTHOR)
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

    private fun create(doc: DashboardDocument): ArtifactVersion<DashboardBody> =
        h.dashboards.create(WORKSPACE, doc, AUTHOR, WriteSurface.MCP)

    private fun createReleased(): ArtifactVersion<DashboardBody> {
        val created = create(h.dashboardDocument(visualizationVersion = 1))
        return h.dashboards.release(WORKSPACE, created.record.id, created.detail.bodyHash, AUTHOR).version
    }

    private fun editedDocument(): DashboardDocument =
        h.dashboardDocument(visualizationVersion = 1) { it.put("display_name", "Updated Dashboard") }

    private fun save(
        id: UUID,
        expectedHash: String,
    ): ArtifactVersion<DashboardBody> = h.dashboards.write(WORKSPACE, id, editedDocument(), expectedHash, AUTHOR, WriteSurface.MCP)

    private fun exportOf(
        id: UUID,
        version: Int,
        document: DashboardDocument,
    ): ArtifactExport<DashboardBody> {
        val body = h.dashboards.validateForImport(WORKSPACE, document).body
        return ArtifactExport(
            id = id,
            name = document.name,
            version = version,
            bodyHash = h.dashboardRepository.computeBodyHash(body),
            releasedAt = Instant.now(),
            body = body,
        )
    }

    private companion object {
        const val FAMILY = "dashboard"
    }
}
