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

    /**
     * #523 (§H) — the builder is called once PER STEP with that step's own entries, so it must read exactly those: for a
     * plan of two steps — the child C's release 1, then the parent P's release 1, whose entry carries a `pins` row naming
     * C at 1 — the first call's rows are C's alone and the second call's are P's alone. The pin in P's entry is the step's
     * dependency record, never a reason to read C again: C's index is read once in total, by the first call.
     */
    @Test
    fun `called per step, each step's rows are those of its own entries and no other - a pins row is not followed`() {
        val child = UUID.randomUUID()
        val parent = UUID.randomUUID()
        val childV1 = ScannedVersion(workspace, ReleaseFamily.PIPELINE, child, 1)
        val parentV1 = ScannedVersion(workspace, ReleaseFamily.PIPELINE, parent, 1)
        every { index.references(childV1) } returns listOf(reference(north))
        every { index.references(parentV1) } returns listOf(reference(south, nodeId = "join"))
        val parentEntry =
            mapper.readTree(
                """{"id": "$parent", "name": "acme/parent", "version": 1,
                   "pins": [{"family": "pipeline", "key": "$child", "version": 1, "id": "$child", "body_hash": "h"}]}""",
            )

        val first = reader.rowsFor(workspace, listOf(payload(child, "acme/child", 1)), emptyList())
        val second = reader.rowsFor(workspace, listOf(parentEntry), emptyList())

        first.map { Triple(it.name, it.version, it.resolved.namespace) } shouldContainExactly
            listOf(Triple("acme/child", 1, listOf("north")))
        second.map { Triple(it.name, it.version, it.resolved.namespace) } shouldContainExactly
            listOf(Triple("acme/parent", 1, listOf("south")))
        verify(exactly = 1) { index.references(childV1) }
        verify(exactly = 1) { index.references(parentV1) }
    }

    @Test
    fun `a resolved namespace of one space is sent verbatim - the space kept in the serialized batch`() {
        val pipeline = UUID.randomUUID()
        every { index.references(ScannedVersion(workspace, ReleaseFamily.PIPELINE, pipeline, 1)) } returns
            listOf(reference(LakeTableIdentity(listOf(" "), "events")))

        val rows = reader.rowsFor(workspace, listOf(payload(pipeline, "acme/p", 1)), emptyList())
        val push =
            PromotionWire.PushStep(
                envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                workspace = "acme",
                sourceEnv = "dev",
                operationId = UUID.randomUUID().toString(),
                stepId = 1,
                planSha256 = "0".repeat(64),
                family = "pipeline",
                formatVersion = 1,
                entries = emptyList(),
                lakeReferences = rows,
                stageRequired = false,
                payloadSha256 = "0".repeat(64),
            )

        mapper
            .readTree(mapper.writeValueAsString(push))
            .path("lake_references")
            .path(0)
            .path("resolved")
            .path("namespace")
            .toString() shouldBe """[" "]"""
    }
}
