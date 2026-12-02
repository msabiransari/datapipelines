package co.datapipelines.web.pipelines

import co.datapipelines.application.lake.LakeReferenceIndexRepository
import co.datapipelines.application.lake.LakeReferenceIndexRepository.StoredScan
import co.datapipelines.application.lake.LakeScanStatus
import co.datapipelines.application.lake.LakeTableIdentity
import co.datapipelines.application.lake.LakeTableReference
import co.datapipelines.application.lake.ScannedVersion
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.release.ReleaseFamily
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #791 §B — the sender's reader of its own lake reference index. The index is a stub keyed by the EXACT
 * [ScannedVersion]: what the reader asks for is the property under test (a pinned child is read at its PIN, never
 * at its current version), so every other key answers rows that would show up if it were asked.
 */
class PromotionLakeReferencesTest {
    private val index = mockk<LakeReferenceIndexRepository>()
    private val reader = PromotionLakeReferences(index)
    private val workspace = UUID.randomUUID()
    private val mapper = PipelineJson.objectMapper()

    private val north = LakeTableIdentity(listOf("north"), "events")
    private val south = LakeTableIdentity(listOf("south"), "events")

    init {
        every { index.references(any()) } returns emptyList()
        every { index.findScan(any()) } returns null
    }

    private fun payload(
        id: UUID,
        name: String,
        version: Int,
    ): JsonNode = mapper.readTree("""{"id": "$id", "name": "$name", "version": $version}""")

    private fun reference(
        resolved: LakeTableIdentity?,
        nodeId: String? = "read",
        selector: String? = null,
        ordinal: Int = 0,
        writtenTable: String = "events",
    ) = LakeTableReference(
        ordinal = ordinal,
        nodeId = nodeId,
        selector = selector,
        templateId = "t/read.sql",
        templateVersion = 1,
        datasourceName = "lake_main",
        writtenCatalog = null,
        writtenSchema = null,
        writtenTable = writtenTable,
        resolved = resolved,
        timeTravel = false,
        statementIndex = 0,
    )

    @Test
    fun `a pinned child is read at its PINNED version 1, never at its current version 2`() {
        val child = UUID.randomUUID()
        val v1 = ScannedVersion(workspace, ReleaseFamily.PIPELINE, child, 1)
        val v2 = ScannedVersion(workspace, ReleaseFamily.PIPELINE, child, 2)
        every { index.findScan(v1) } returns StoredScan("acme/child", LakeScanStatus.EXACT, 2)
        every { index.findScan(v2) } returns StoredScan("acme/child", LakeScanStatus.EXACT, 2)
        every { index.references(v1) } returns listOf(reference(north))
        every { index.references(v2) } returns listOf(reference(south, writtenTable = "events_next"))

        val rows = reader.rowsFor(workspace, listOf(payload(child, "acme/child", 1)), emptyList())

        verify(exactly = 1) { index.references(v1) }
        verify(exactly = 0) { index.references(v2) }
        rows shouldContainExactly
            listOf(
                PromotionWire.LakeReference(
                    family = "pipeline",
                    name = "acme/child",
                    version = 1,
                    nodeId = "read",
                    datasource = "lake_main",
                    written = PromotionWire.LakeWrittenName(null, null, "events"),
                    resolved = PromotionWire.LakeIdentity(listOf("north"), "events"),
                ),
            )
    }

    @Test
    fun `a pipeline absent from the arm - the target holds it - contributes no row`() {
        val emitted = UUID.randomUUID()
        val held = UUID.randomUUID()
        every { index.references(ScannedVersion(workspace, ReleaseFamily.PIPELINE, held, 1)) } returns listOf(reference(north))

        reader.rowsFor(workspace, listOf(payload(emitted, "acme/emitted", 1)), emptyList()).shouldBeEmpty()
        verify(exactly = 0) { index.references(ScannedVersion(workspace, ReleaseFamily.PIPELINE, held, 1)) }
    }

    @Test
    fun `a set entry gives parameter_set rows with selector, after the pipelines`() {
        val pipeline = UUID.randomUUID()
        val set = UUID.randomUUID()
        every { index.references(ScannedVersion(workspace, ReleaseFamily.PIPELINE, pipeline, 3)) } returns listOf(reference(north))
        every { index.references(ScannedVersion(workspace, ReleaseFamily.PARAMETER_SET, set, 2)) } returns
            listOf(reference(south, nodeId = null, selector = "zone"))

        val rows = reader.rowsFor(workspace, listOf(payload(pipeline, "acme/p", 3)), listOf(payload(set, "acme/s", 2)))

        rows.map { Triple(it.family, it.nodeId, it.selector) } shouldContainExactly
            listOf(Triple("pipeline", "read", null), Triple("parameter_set", null, "zone"))
        rows[1].version shouldBe 2
        rows[1].name shouldBe "acme/s"
    }

    @Test
    fun `an unresolved reference sends no row, and two positions with the same members send one`() {
        val pipeline = UUID.randomUUID()
        every { index.references(ScannedVersion(workspace, ReleaseFamily.PIPELINE, pipeline, 1)) } returns
            listOf(reference(null, ordinal = 0), reference(north, ordinal = 1), reference(north, ordinal = 2))

        reader.rowsFor(workspace, listOf(payload(pipeline, "acme/p", 1)), emptyList()).size shouldBe 1
    }

    @Test
    fun `a resolved namespace of one space is sent verbatim - the space kept in the serialized batch`() {
        val pipeline = UUID.randomUUID()
        every { index.references(ScannedVersion(workspace, ReleaseFamily.PIPELINE, pipeline, 1)) } returns
            listOf(reference(LakeTableIdentity(listOf(" "), "events")))

        val rows = reader.rowsFor(workspace, listOf(payload(pipeline, "acme/p", 1)), emptyList())
        val batch = PromotionWire.Batch(sourceEnv = "dev", keyFingerprint = "fp", workspace = "acme", lakeReferences = rows)

        mapper
            .readTree(mapper.writeValueAsString(batch))
            .path("lake_references")
            .path(0)
            .path("resolved")
            .path("namespace")
            .toString() shouldBe """[" "]"""
    }
}
