package co.datapipelines.visualization

import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.pipeline.release.StagedVersionReservation
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.VisualizationTestDb.AUTHOR
import co.datapipelines.visualization.VisualizationTestDb.WORKSPACE
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** Verifies ArtifactLifecycle staged-version reservation calls and transactional rollback for visualizations and dashboards (#1291 Be). */
class StagedVersionReservationLifecycleTest {
    @BeforeEach
    fun clean() {
        VisualizationTestDb.reset()
    }

    private data class NameCall(
        val family: String,
        val name: String,
    )

    private data class VersionCall(
        val family: String,
        val identity: List<String>,
        val version: Int,
        val action: String,
    )

    private class RecordingRefusingReservation : StagedVersionReservation {
        val nameCalls = mutableListOf<NameCall>()
        val versionCalls = mutableListOf<VersionCall>()
        var refuseName: Boolean = false
        var refuseVersionAction: String? = null

        override fun requireNameNotStaged(
            workspaceId: UUID,
            familyWire: String,
            logicalName: String,
            expectedIdentity: List<String>?,
        ) {
            nameCalls += NameCall(familyWire, logicalName)
            if (refuseName) {
                throw DatapipelinesException("test.staged.name_reserved", "reserved name $logicalName")
            }
        }

        override fun requireVersionNotStaged(
            workspaceId: UUID,
            familyWire: String,
            identityComponents: List<String>,
            version: Int,
            action: String,
        ) {
            versionCalls += VersionCall(familyWire, identityComponents, version, action)
            if (refuseVersionAction == action) {
                throw DatapipelinesException("test.staged.version_reserved", "reserved version $version for $action")
            }
        }

        fun reset() {
            nameCalls.clear()
            versionCalls.clear()
            refuseName = false
            refuseVersionAction = null
        }
    }

    @Test
    fun `Be visualization create and save enforce name and version reservations and roll back refused writes`() {
        val reservation = RecordingRefusingReservation()
        val h = LifecycleHarness(stagedReservation = reservation)
        val doc = h.visualizationDocument()

        reservation.refuseName = true
        shouldThrow<DatapipelinesException> {
            h.visualizations.create(WORKSPACE, doc, AUTHOR, WriteSurface.MCP)
        }.code shouldBe "test.staged.name_reserved"
        reservation.nameCalls shouldBe listOf(NameCall("visualization", doc.name))
        h.visualizations.listAll(WORKSPACE, ReadLens.Everything).shouldBeEmpty()

        reservation.reset()
        reservation.refuseVersionAction = "create"
        shouldThrow<DatapipelinesException> {
            h.visualizations.create(WORKSPACE, doc, AUTHOR, WriteSurface.MCP)
        }.code shouldBe "test.staged.version_reserved"
        reservation.versionCalls.single().let { call ->
            call.family shouldBe "visualization"
            call.identity.size shouldBe 1
            call.version shouldBe 1
            call.action shouldBe "create"
        }
        h.visualizations.listAll(WORKSPACE, ReadLens.Everything).shouldBeEmpty()

        reservation.reset()
        val created = h.visualizations.create(WORKSPACE, doc, AUTHOR, WriteSurface.MCP).version
        val id = created.record.id
        val released = h.visualizations.release(WORKSPACE, id, created.detail.bodyHash, AUTHOR).version

        val editedDoc = h.visualizationDocument { it.put("display_name", "Updated Revenue") }
        reservation.reset()
        reservation.refuseVersionAction = "save"
        shouldThrow<DatapipelinesException> {
            h.visualizations.write(WORKSPACE, id, editedDoc, released.detail.bodyHash, AUTHOR, WriteSurface.MCP)
        }.code shouldBe "test.staged.version_reserved"
        reservation.versionCalls shouldBe listOf(VersionCall("visualization", listOf(id.toString()), 2, "save"))
        h.visualizations.listVersions(WORKSPACE, ReadLens.Everything, id).map { it.version } shouldBe listOf(1)
        h.visualizations
            .findWorking(WORKSPACE, ReadLens.Everything, id)
            ?.record
            ?.currentVersion shouldBe 1
    }

    @Test
    fun `Be visualization restore, switch and import enforce version reservations without mutating state`() {
        val reservation = RecordingRefusingReservation()
        val h = LifecycleHarness(stagedReservation = reservation)
        val created = h.visualizations.create(WORKSPACE, h.visualizationDocument(), AUTHOR, WriteSurface.MCP).version
        val id = created.record.id
        h.visualizations.release(WORKSPACE, id, created.detail.bodyHash, AUTHOR)

        h.visualizations.discardVersion(WORKSPACE, id, 1, AUTHOR)
        reservation.reset()
        reservation.refuseVersionAction = "restore"
        shouldThrow<DatapipelinesException> {
            h.visualizations.restoreVersion(WORKSPACE, id, 1)
        }.code shouldBe "test.staged.version_reserved"
        reservation.versionCalls shouldBe listOf(VersionCall("visualization", listOf(id.toString()), 1, "restore"))
        h.visualizations
            .findWorking(WORKSPACE, ReadLens.Everything, id)
            ?.record
            ?.currentVersion shouldBe null

        reservation.reset()
        h.visualizations.restoreVersion(WORKSPACE, id, 1)
        reservation.reset()
        reservation.refuseVersionAction = "switch"
        shouldThrow<DatapipelinesException> {
            h.visualizations.switchCurrent(WORKSPACE, id, 1)
        }.code shouldBe "test.staged.version_reserved"
        reservation.versionCalls shouldBe listOf(VersionCall("visualization", listOf(id.toString()), 1, "switch"))
        h.visualizations
            .findWorking(WORKSPACE, ReadLens.Everything, id)
            ?.record
            ?.currentVersion shouldBe 1

        val importId = UUID.randomUUID()
        val importDoc = h.visualizationDocument(name = "finance/visualizations/imported_rev")
        val export =
            ArtifactExport(
                id = importId,
                name = importDoc.name,
                version = 4,
                bodyHash = h.visualizationRepository.computeBodyHash(importDoc.body),
                releasedAt = Instant.now(),
                body = importDoc.body,
            )
        reservation.reset()
        reservation.refuseVersionAction = "import"
        shouldThrow<DatapipelinesException> {
            h.visualizations.import(WORKSPACE, export, AUTHOR)
        }.code shouldBe "test.staged.version_reserved"
        reservation.versionCalls shouldBe listOf(VersionCall("visualization", listOf(importId.toString()), 4, "import"))
        h.visualizations.listAll(WORKSPACE, ReadLens.Everything).map { it.record.id } shouldBe listOf(id)
    }

    @Test
    fun `Be dashboard create and save enforce name and version reservations and roll back refused writes`() {
        val reservation = RecordingRefusingReservation()
        val h = LifecycleHarness(stagedReservation = reservation)
        val viz = h.createVisualization()
        h.visualizations.release(WORKSPACE, viz.record.id, viz.detail.bodyHash, AUTHOR)
        val doc = h.dashboardDocument(visualizationVersion = 1)

        reservation.reset()
        reservation.refuseName = true
        shouldThrow<DatapipelinesException> {
            h.dashboards.create(WORKSPACE, doc, AUTHOR, WriteSurface.MCP)
        }.code shouldBe "test.staged.name_reserved"
        reservation.nameCalls shouldBe listOf(NameCall("dashboard", doc.name))
        h.dashboards.listAll(WORKSPACE, ReadLens.Everything).shouldBeEmpty()

        reservation.reset()
        reservation.refuseVersionAction = "create"
        shouldThrow<DatapipelinesException> {
            h.dashboards.create(WORKSPACE, doc, AUTHOR, WriteSurface.MCP)
        }.code shouldBe "test.staged.version_reserved"
        reservation.versionCalls.single().let { call ->
            call.family shouldBe "dashboard"
            call.identity.size shouldBe 1
            call.version shouldBe 1
            call.action shouldBe "create"
        }
        h.dashboards.listAll(WORKSPACE, ReadLens.Everything).shouldBeEmpty()

        reservation.reset()
        val created = h.dashboards.create(WORKSPACE, doc, AUTHOR, WriteSurface.MCP)
        val id = created.record.id
        val released = h.dashboards.release(WORKSPACE, id, created.detail.bodyHash, AUTHOR).version

        val editedDoc = h.dashboardDocument(visualizationVersion = 1) { it.put("display_name", "Updated Dashboard") }
        reservation.reset()
        reservation.refuseVersionAction = "save"
        shouldThrow<DatapipelinesException> {
            h.dashboards.write(WORKSPACE, id, editedDoc, released.detail.bodyHash, AUTHOR, WriteSurface.MCP)
        }.code shouldBe "test.staged.version_reserved"
        reservation.versionCalls shouldBe listOf(VersionCall("dashboard", listOf(id.toString()), 2, "save"))
        h.dashboards.listVersions(WORKSPACE, ReadLens.Everything, id).map { it.version } shouldBe listOf(1)
        h.dashboards
            .findWorking(WORKSPACE, ReadLens.Everything, id)
            ?.record
            ?.currentVersion shouldBe 1
    }

    @Test
    fun `Be dashboard restore, switch and import enforce version reservations without mutating state`() {
        val reservation = RecordingRefusingReservation()
        val h = LifecycleHarness(stagedReservation = reservation)
        val viz = h.createVisualization()
        h.visualizations.release(WORKSPACE, viz.record.id, viz.detail.bodyHash, AUTHOR)
        val doc = h.dashboardDocument(visualizationVersion = 1)

        val created = h.dashboards.create(WORKSPACE, doc, AUTHOR, WriteSurface.MCP)
        val id = created.record.id
        h.dashboards.release(WORKSPACE, id, created.detail.bodyHash, AUTHOR)

        h.dashboards.discardVersion(WORKSPACE, id, 1, AUTHOR)
        reservation.reset()
        reservation.refuseVersionAction = "restore"
        shouldThrow<DatapipelinesException> {
            h.dashboards.restoreVersion(WORKSPACE, id, 1)
        }.code shouldBe "test.staged.version_reserved"
        reservation.versionCalls shouldBe listOf(VersionCall("dashboard", listOf(id.toString()), 1, "restore"))
        h.dashboards
            .findWorking(WORKSPACE, ReadLens.Everything, id)
            ?.record
            ?.currentVersion shouldBe null

        reservation.reset()
        h.dashboards.restoreVersion(WORKSPACE, id, 1)
        reservation.reset()
        reservation.refuseVersionAction = "switch"
        shouldThrow<DatapipelinesException> {
            h.dashboards.switchCurrent(WORKSPACE, id, 1)
        }.code shouldBe "test.staged.version_reserved"
        reservation.versionCalls shouldBe listOf(VersionCall("dashboard", listOf(id.toString()), 1, "switch"))
        h.dashboards
            .findWorking(WORKSPACE, ReadLens.Everything, id)
            ?.record
            ?.currentVersion shouldBe 1

        val importId = UUID.randomUUID()
        val importDoc = h.dashboardDocument(visualizationVersion = 1, name = "finance/dashboards/imported_dash")
        val export =
            ArtifactExport(
                id = importId,
                name = importDoc.name,
                version = 3,
                bodyHash = h.dashboardRepository.computeBodyHash(importDoc.body),
                releasedAt = Instant.now(),
                body = importDoc.body,
            )
        reservation.reset()
        reservation.refuseVersionAction = "import"
        shouldThrow<DatapipelinesException> {
            h.dashboards.import(WORKSPACE, export, AUTHOR)
        }.code shouldBe "test.staged.version_reserved"
        reservation.versionCalls shouldBe listOf(VersionCall("dashboard", listOf(importId.toString()), 3, "import"))
        h.dashboards.listAll(WORKSPACE, ReadLens.Everything).map { it.record.id } shouldBe listOf(id)
    }
}
