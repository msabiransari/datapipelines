package co.datapipelines.application.lake

import co.datapipelines.datasources.LakeRegisteredTable
import co.datapipelines.datasources.LakeTableCatalog
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * The receiver's check (slice D-E) over a stubbed index — the answer it reads is the question here, so the index is a
 * stub of `references`; the availability is the REAL "row present" predicate over an in-memory registry.
 */
class LakePromotionCheckTest {
    private val mapper = ObjectMapper()
    private val workspace = UUID.randomUUID()
    private val pipeline = ScannedVersion(workspace, ReleaseFamily.PIPELINE, UUID.randomUUID(), 3)
    private val set = ScannedVersion(workspace, ReleaseFamily.PARAMETER_SET, UUID.randomUUID(), 2)

    private val registry = mutableMapOf<String, List<LakeRegisteredTable>>()
    private val availability = RegisteredLakeTableAvailability(LakeTableCatalog { registry[it].orEmpty() })
    private val index = mockk<LakeReferenceIndexRepository>()

    private fun registered(
        datasource: String,
        vararg tables: LakeTableIdentity,
    ) {
        registry[datasource] =
            tables.map { LakeRegisteredTable(it.namespace, it.table, "parquet", "s3://bucket/${it.table}", null, null) }
    }

    private fun reference(
        resolved: LakeTableIdentity?,
        nodeId: String? = "read",
        selector: String? = null,
        datasource: String = "lake",
        ordinal: Int = 0,
        writtenTable: String = resolved?.table ?: "bare",
        writtenCatalog: String? = null,
        writtenSchema: String? = null,
    ) = LakeTableReference(
        ordinal = ordinal,
        nodeId = nodeId,
        selector = selector,
        templateId = "t/read.sql",
        templateVersion = 1,
        datasourceName = datasource,
        writtenCatalog = writtenCatalog,
        writtenSchema = writtenSchema,
        writtenTable = writtenTable,
        resolved = resolved,
        timeTravel = false,
        statementIndex = 0,
    )

    private fun passes(
        landed: LakePromotionCheck.Landed,
        routes: PromotionRoutes = PromotionRoutes.of(emptyMap()),
    ) = LakePromotionCheck(index, availability).refuseUnavailable(listOf(landed), routes)

    private val events = LakeTableIdentity(listOf("lk"), "events")
    private val zones = LakeTableIdentity(listOf("lk"), "zones")

    private fun refusal(
        check: LakePromotionCheck,
        landed: List<LakePromotionCheck.Landed>,
        routes: PromotionRoutes = PromotionRoutes.of(emptyMap()),
    ): DatapipelinesException = shouldThrow<DatapipelinesException> { check.refuseUnavailable(landed, routes) }

    @Suppress("UNCHECKED_CAST")
    private fun unavailable(e: DatapipelinesException) = e.details["unavailable"] as List<Map<String, Any?>>

    @Test
    fun `every reference registered here - the batch passes`() {
        registered("lake", events)
        every { index.references(pipeline) } returns listOf(reference(events))
        passes(LakePromotionCheck.Landed(pipeline, "p/read"))
    }

    @Test
    fun `an absent table refuses the batch once, naming version, site, datasource, table and state`() {
        registered("lake", events)
        every { index.references(pipeline) } returns listOf(reference(events), reference(zones, ordinal = 1))
        every { index.references(set) } returns listOf(reference(zones, nodeId = null, selector = "zone"))

        val e =
            refusal(
                LakePromotionCheck(index, availability),
                listOf(LakePromotionCheck.Landed(pipeline, "p/read"), LakePromotionCheck.Landed(set, "s/filters")),
            )

        e.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_LAKE_TABLE_UNAVAILABLE
        e.details.containsKey("target") shouldBe false
        unavailable(e) shouldContainExactly
            listOf(
                mapOf(
                    "family" to "pipeline",
                    "name" to "p/read",
                    "version" to 3,
                    "node_id" to "read",
                    "datasource" to "lake",
                    "table" to "lk.zones",
                    "state" to "absent",
                    "via" to emptyList<String>(),
                ),
                mapOf(
                    "family" to "parameter_set",
                    "name" to "s/filters",
                    "version" to 2,
                    "selector" to "zone",
                    "datasource" to "lake",
                    "table" to "lk.zones",
                    "state" to "absent",
                    "via" to emptyList<String>(),
                ),
            )
        e.details["unavailable_truncated"] shouldBe false
        e.message!!.contains("lk.zones") shouldBe true
    }

    @Test
    fun `the registry is read per datasource NAME and identifiers compare case-insensitively`() {
        registered("lake", LakeTableIdentity(listOf("LK"), "Events"))
        registered("other", zones)
        every { index.references(pipeline) } returns listOf(reference(events), reference(zones, datasource = "lake", ordinal = 1))

        unavailable(refusal(LakePromotionCheck(index, availability), listOf(LakePromotionCheck.Landed(pipeline, "p"))))
            .map { it["table"] } shouldContainExactly listOf("lk.zones")
    }

    @Test
    fun `an unresolved BARE name refuses the batch - one row, state unresolved, the name as written (#791 A1)`() {
        every { index.references(pipeline) } returns listOf(reference(null, writtenTable = "Events"))

        val e = refusal(LakePromotionCheck(index, availability), listOf(LakePromotionCheck.Landed(pipeline, "p/read")))

        e.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_LAKE_TABLE_UNAVAILABLE
        unavailable(e) shouldContainExactly
            listOf(
                mapOf(
                    "family" to "pipeline",
                    "name" to "p/read",
                    "version" to 3,
                    "node_id" to "read",
                    "datasource" to "lake",
                    "table" to "Events",
                    "state" to "unresolved",
                    "via" to emptyList<String>(),
                ),
            )
        e.details["unavailable_truncated"] shouldBe false
        e.message shouldBe
            "The batch reads 1 lake table name(s) this deployment cannot serve (Events). State absent: the table is not " +
            "registered here; register it. State unresolved: the name is written without a namespace and this " +
            "deployment's registry for that datasource does not hold exactly one; register the table if that registry is " +
            "empty, otherwise release a version that writes the namespace. Nothing was applied."
    }

    @Test
    fun `an unresolved bare name on a SELECTOR site carries selector and no node_id (#791 A2)`() {
        every { index.references(set) } returns listOf(reference(null, nodeId = null, selector = "zone", writtenTable = "zones"))

        val row =
            unavailable(
                refusal(LakePromotionCheck(index, availability), listOf(LakePromotionCheck.Landed(set, "s/filters"))),
            ).single()
        row["selector"] shouldBe "zone"
        row.containsKey("node_id") shouldBe false
        row["family"] shouldBe "parameter_set"
        row["state"] shouldBe "unresolved"
    }

    @Test
    fun `one site reading a bare name twice is one row, the same bare name on two sites is two (#791 A3)`() {
        every { index.references(pipeline) } returns
            listOf(
                reference(null, writtenTable = "events"),
                reference(null, writtenTable = "EVENTS", ordinal = 1),
                reference(null, nodeId = "other", writtenTable = "events", ordinal = 2),
            )

        unavailable(refusal(LakePromotionCheck(index, availability), listOf(LakePromotionCheck.Landed(pipeline, "p"))))
            .map { it["node_id"] to it["table"] } shouldContainExactly listOf("read" to "events", "other" to "events")
    }

    @Test
    fun `an unresolved name that writes a catalog and a schema is admitted - kind (a), the #790 ruling (#791 A4)`() {
        every { index.references(pipeline) } returns
            listOf(reference(null, writtenCatalog = "cat", writtenSchema = "north", writtenTable = "events"))
        passes(LakePromotionCheck.Landed(pipeline, "p"))
    }

    @Test
    fun `an absent table and an unresolved bare name are ONE refusal, two rows, in the index's order (#791 A5)`() {
        registered("lake", events)
        every { index.references(pipeline) } returns
            listOf(
                reference(null, nodeId = "bare", writtenTable = "trips"),
                reference(zones, ordinal = 1),
                reference(events, nodeId = "ok", ordinal = 2),
            )

        val e = refusal(LakePromotionCheck(index, availability), listOf(LakePromotionCheck.Landed(pipeline, "p")))
        unavailable(e).map { Triple(it["node_id"], it["table"], it["state"]) } shouldContainExactly
            listOf(Triple("bare", "trips", "unresolved"), Triple("read", "lk.zones", "absent"))
        e.message!!.startsWith("The batch reads 2 lake table name(s) this deployment cannot serve (trips, lk.zones).") shouldBe true
    }

    private val north = LakeTableIdentity(listOf("north"), "events")
    private val south = LakeTableIdentity(listOf("south"), "events")

    private fun sent(
        resolved: LakeTableIdentity,
        version: Int = 3,
        name: String = "p/read",
        family: String = "pipeline",
        nodeId: String? = "read",
        selector: String? = null,
        writtenTable: String = "events",
    ) = LakePromotionCheck.SenderResolution(family, name, version, nodeId, selector, "lake", null, null, writtenTable, resolved)

    private fun compare(
        sender: List<LakePromotionCheck.SenderResolution>,
        check: LakePromotionCheck = LakePromotionCheck(index, availability),
    ) = check.compareResolutions(listOf(LakePromotionCheck.Landed(pipeline, "p/read")), sender)

    @Test
    fun `the same position resolved to a different namespace is one warning, sender and target named (#791 B)`() {
        every { index.references(pipeline) } returns listOf(reference(south, writtenTable = "events"))

        val result = compare(listOf(sent(north)))

        result.total shouldBe 1
        result.rows shouldContainExactly
            listOf(
                LakePromotionCheck.ResolutionWarning(
                    family = "pipeline",
                    name = "p/read",
                    version = 3,
                    nodeId = "read",
                    selector = null,
                    datasource = "lake",
                    writtenCatalog = null,
                    writtenSchema = null,
                    writtenTable = "events",
                    sender = north,
                    target = south,
                ),
            )
    }

    @Test
    fun `identities differing only in case are the same table - no warning`() {
        every { index.references(pipeline) } returns
            listOf(reference(LakeTableIdentity(listOf("North"), "EVENTS"), writtenTable = "events"))
        compare(listOf(sent(north))).total shouldBe 0
    }

    @Test
    fun `a sender row for a version that did not land matches nothing`() {
        every { index.references(pipeline) } returns listOf(reference(south, writtenTable = "events"))
        compare(listOf(sent(north, version = 4), sent(north, name = "p/other"))) shouldBe
            LakePromotionCheck.ResolutionComparison(positions = 1, matchedPositions = 0, total = 0, rows = emptyList())
    }

    @Test
    fun `two sender identities for one key, one of them the receiver's - no warning`() {
        every { index.references(pipeline) } returns listOf(reference(south, writtenTable = "events"))
        compare(listOf(sent(north), sent(south))).total shouldBe 0
    }

    @Test
    fun `the warning carries the FIRST sender identity for the key, in request order`() {
        every { index.references(pipeline) } returns listOf(reference(south, writtenTable = "events"))
        val other = LakeTableIdentity(listOf("west"), "events")
        compare(listOf(sent(other), sent(north))).rows.single().sender shouldBe other
    }

    @Test
    fun `a receiver row with no sender row is no warning, and a sender row of an unknown family or site shape has no effect`() {
        every { index.references(pipeline) } returns listOf(reference(south, writtenTable = "events"))
        compare(emptyList()).total shouldBe 0
        compare(
            listOf(
                sent(north, family = "pipeline_v9"),
                sent(north, nodeId = null, selector = null),
                sent(north, selector = "both"),
            ),
        ).total shouldBe 0
    }

    @Test
    fun `51 warnings - total 51, the first 50 rows, in ordinal order`() {
        every { index.references(pipeline) } returns
            (51 downTo 1).map { reference(LakeTableIdentity(listOf("south"), "t$it"), nodeId = "n$it", ordinal = it) }
        val sender = (1..51).map { sent(LakeTableIdentity(listOf("north"), "t$it"), nodeId = "n$it", writtenTable = "t$it") }

        val result = compare(sender)

        result.total shouldBe 51
        result.rows.size shouldBe 50
        result.rows.map { it.nodeId } shouldContainExactly (1..50).map { "n$it" }
    }

    @Test
    fun `one site reading a table twice is reported once, and the list is bounded`() {
        every { index.references(pipeline) } returns
            listOf(reference(zones), reference(zones, ordinal = 1)) +
            (1..5).map { reference(LakeTableIdentity(listOf("lk"), "t$it"), nodeId = "n$it", ordinal = it + 1) }

        val e = refusal(LakePromotionCheck(index, availability, maxReported = 3), listOf(LakePromotionCheck.Landed(pipeline, "p")))
        unavailable(e).size shouldBe 3
        e.details["unavailable_truncated"] shouldBe true
    }

    private val nested = LakeTableIdentity(listOf("a", "b"), "c")
    private val dottedNamespace = LakeTableIdentity(listOf("a.b"), "c")

    private fun refusedRows(vararg references: LakeTableReference): List<Map<String, Any?>> {
        every { index.references(pipeline) } returns references.toList()
        return unavailable(refusal(LakePromotionCheck(index, availability), listOf(LakePromotionCheck.Landed(pipeline, "p"))))
    }

    @Test
    fun `two tables that print one text - the registered one first - the second is still asked and refused once (#1163 case 1)`() {
        registered("lake", nested)

        val rows = refusedRows(reference(nested), reference(dottedNamespace, ordinal = 1))

        rows.size shouldBe 1
        rows.single()["table"] shouldBe "a.b.c"
    }

    @Test
    fun `two tables that print one text - the absent one first - the same single refusal (#1163 case 2)`() {
        registered("lake", nested)

        val rows = refusedRows(reference(dottedNamespace), reference(nested, ordinal = 1))

        rows.size shouldBe 1
        rows.single()["table"] shouldBe "a.b.c"
    }

    @Test
    fun `one identity in two cases is one row and it is the first (#1163 case 3)`() {
        val rows =
            refusedRows(
                reference(LakeTableIdentity(listOf("LK"), "Zones")),
                reference(LakeTableIdentity(listOf("lk"), "zones"), ordinal = 1),
            )

        rows.map { it["table"] } shouldContainExactly listOf("LK.Zones")
    }

    @Test
    fun `two absent identities that print one text are two rows (#1163 case 4)`() {
        val rows = refusedRows(reference(nested), reference(dottedNamespace, ordinal = 1))

        rows.map { it["table"] } shouldContainExactly listOf("a.b.c", "a.b.c")
    }

    @Test
    fun `one identity at two sites is two rows (#1163 case 5)`() {
        val rows = refusedRows(reference(zones), reference(zones, nodeId = "other", ordinal = 1))

        rows.map { it["node_id"] } shouldContainExactly listOf("read", "other")
    }

    @Test
    fun `one identity under two datasources is two rows (#1163 case 6)`() {
        registered("lake")
        registered("lake2")

        val rows = refusedRows(reference(zones), reference(zones, datasource = "lake2", ordinal = 1))

        rows.map { it["datasource"] } shouldContainExactly listOf("lake", "lake2")
    }

    @Test
    fun `one identity in two spellings that lowercase keeps apart is one row (#1163 case 7)`() {
        val sigma = "σ"
        val finalSigma = "ς"
        sigma.equals(finalSigma, ignoreCase = true) shouldBe true
        (sigma.lowercase() == finalSigma.lowercase()) shouldBe false

        val rows =
            refusedRows(
                reference(LakeTableIdentity(listOf("lk"), sigma)),
                reference(LakeTableIdentity(listOf("lk"), finalSigma), ordinal = 1),
            )

        rows.map { it["table"] } shouldContainExactly listOf("lk.$sigma")
    }

    @Test
    fun `via names the batch's pinning chains, outermost first`() {
        every { index.references(pipeline) } returns listOf(reference(zones))
        val child = node("""{"name": "p/read", "version": 3}""")
        val parent = node("""{"name": "p/parent", "version": 1, "nodes": [{"id": "run", "pipeline": {"name": "p/read", "version": 3}}]}""")
        val viz = node("""{"name": "v/chart", "version": 4, "source": {"pipeline": {"name": "p/parent", "version": 1}}}""")
        val dash = node("""{"name": "d/board", "version": 2, "layout": [{"visualization": {"name": "v/chart", "version": 4}}]}""")
        val routes =
            PromotionRoutes.of(
                mapOf("pipeline" to listOf(child, parent), "visualization" to listOf(viz), "dashboard" to listOf(dash)),
            )

        unavailable(refusal(LakePromotionCheck(index, availability), listOf(LakePromotionCheck.Landed(pipeline, "p/read")), routes))
            .single()["via"] shouldBe listOf("dashboard:d/board@2 > visualization:v/chart@4 > pipeline:p/parent@1")
    }

    @Test
    fun `a member nothing pins has no route, and a pin of another version is not a route`() {
        val parent = node("""{"name": "p/parent", "version": 1, "x": {"pipeline": {"name": "p/read", "version": 2}}}""")
        val routes = PromotionRoutes.of(mapOf("pipeline" to listOf(parent)))
        routes.pathsTo("pipeline", "p/read", 3).shouldBeEmpty()
        routes.pathsTo("pipeline", "p/read", 2) shouldContainExactly listOf("pipeline:p/parent@1")
    }

    private fun node(json: String): JsonNode = mapper.readTree(json)
}
