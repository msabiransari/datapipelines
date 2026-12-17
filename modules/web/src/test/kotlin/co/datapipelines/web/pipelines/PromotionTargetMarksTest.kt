package co.datapipelines.web.pipelines

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.Permission
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.dependencies.Capabilities
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.LookupScope
import co.datapipelines.dependencies.Node
import co.datapipelines.dependencies.ObjectAddress
import co.datapipelines.dependencies.Operational
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.Resolution
import co.datapipelines.dependencies.ResolvedIdentity
import co.datapipelines.dependencies.Selector
import co.datapipelines.dependencies.VersionInfo
import co.datapipelines.dependencies.wire.TargetState
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.web.dependencies.TargetMark
import co.datapipelines.web.dependencies.TargetMarks
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * #888 §C (layer U) — [PromotionTargetMarks] and [targetMarksOf] through a REAL [PromotionTargetClient] over a loopback
 * `HttpServer` that counts its inventory GETs, with the injected clock (`PromotionTargetClientCacheTest`'s pattern). A
 * VALID answer is the product's inventory type serialized by the product's mapper inside the success envelope; every
 * other fixture is that document with ONE named mutation of its JSON tree, or raw bytes for the two that are not JSON.
 *
 * The decision table's cases each assert the pipeline node FIRST, then the API node and the datasource nodes. Cases 18
 * and 19 hand [targetMarksOf] a `Present` the test builds — no HTTP and no decoder — the witnesses of plants P21, P22.
 */
@Suppress("LargeClass") // one method per row of the decision table, as the brief's plant table selects them
class PromotionTargetMarksTest {
    private var now = 0L
    private val requests = AtomicInteger()
    private val registry = SimpleMeterRegistry()
    private var server: HttpServer? = null

    /** What the stub answers the Nth inventory request (0-based) for a workspace: a status and a body. */
    private var respond: (workspace: String, index: Int) -> Pair<Int, String> = { workspace, _ ->
        OK to
            envelope(document(workspace = workspace))
    }

    // raw-list-appender: synchronous — the client's blocking send logs on the test thread
    private val logged = ListAppender<ILoggingEvent>().also { it.start() }
    private val logger = LoggerFactory.getLogger(PromotionTargetClient::class.java) as Logger

    init {
        logger.addAppender(logged)
    }

    /** #1169 — every client this class builds owns a deadline timer: the teardown closes each, after a failed assertion too. */
    private val clients = mutableListOf<PromotionTargetClient>()

    @AfterEach
    fun stop() {
        clients.forEach(PromotionTargetClient::close)
        server?.stop(0)
        logger.detachAppender(logged)
    }

    // ---- who, and how often ----

    @Test
    fun `case 1a - a viewer gets NONE and makes zero GETs`() {
        val source = source(serve(), ttlSeconds = 60)

        source.marksFor(principal(WorkspaceRole.VIEWER)) shouldBe TargetMarks.NONE
        requests.get() shouldBe 0
    }

    @Test
    fun `case 1b - a principal that does not hold promotion-read makes zero GETs whatever its role says`() {
        val source = source(serve(), ttlSeconds = 60)
        val keyed = principal(WorkspaceRole.WORKSPACE_ADMIN).copy(authMethod = AuthMethod.API_KEY, keyRole = KeyRole.API_CALLER)
        keyed.holds(Permission.PROMOTION_READ) shouldBe false

        source.marksFor(keyed) shouldBe TargetMarks.NONE
        requests.get() shouldBe 0
    }

    @Test
    fun `case 1c - a viewer with the target stopped gets NONE, no lens_unavailable line and no probe counted`() {
        val url = serve()
        server?.stop(0)
        val source = source(url, ttlSeconds = 60)

        source.marksFor(principal(WorkspaceRole.VIEWER)) shouldBe TargetMarks.NONE
        logged.list.none { it.formattedMessage.contains("lens_unavailable") } shouldBe true
        probes() shouldBe 0.0
    }

    @Test
    fun `case 2 - an author, a promoter, a workspace admin and a super admin in one window each get marks for ONE GET`() {
        val source = source(serve(), ttlSeconds = 60)

        listOf(principal(WorkspaceRole.AUTHOR), principal(WorkspaceRole.PROMOTER), principal(WorkspaceRole.WORKSPACE_ADMIN), superAdmin())
            .forEach { who ->
                withClue(who.heldRole) { source.marksFor(who).markOf(PIPELINE) shouldBe TargetMark(TargetState.SAME, OWN) }
            }
        requests.get() shouldBe 1
    }

    @Test
    fun `case 3a - no target configured is NONE`() {
        unconfigured().marksFor(principal(WorkspaceRole.AUTHOR)) shouldBe TargetMarks.NONE
    }

    @Test
    fun `case 3b - no target configured makes zero GETs`() {
        serve()
        unconfigured().marksFor(principal(WorkspaceRole.AUTHOR))
        requests.get() shouldBe 0
    }

    @Test
    fun `case 3c - no target configured logs no lens_unavailable line`() {
        unconfigured().marksFor(principal(WorkspaceRole.AUTHOR))
        logged.list.none { it.formattedMessage.contains("lens_unavailable") } shouldBe true
    }

    @Test
    fun `case 4 - TTL above 0 - the lens's read then the source is one GET, invalidate and the window's end one more each`() {
        val client = client(serve(), ttlSeconds = 60)
        val source = PromotionTargetMarks(client)

        client.cachedInventory(WS)
        source.marksFor(principal(WorkspaceRole.AUTHOR))
        requests.get() shouldBe 1
        client.invalidate(WS)
        source.marksFor(principal(WorkspaceRole.AUTHOR))
        requests.get() shouldBe 2
        now += 61_000_000_000L
        source.marksFor(principal(WorkspaceRole.AUTHOR))
        requests.get() shouldBe 3
    }

    @Test
    fun `case 5 - TTL 0 - the lens's read then the source is two GETs, and the marks are the second answer's`() {
        respond = { workspace, index ->
            val version = if (index == 0) OWN - 1 else OWN
            OK to envelope(document(workspace = workspace, pipelines = listOf(pipelineRow(newest = version))))
        }
        val client = client(serve(), ttlSeconds = 0)

        client.cachedInventory(WS)
        val marks = PromotionTargetMarks(client).marksFor(principal(WorkspaceRole.AUTHOR))

        requests.get() shouldBe 2
        marks.markOf(PIPELINE) shouldBe TargetMark(TargetState.SAME, OWN)
    }

    @Test
    fun `case 6a - two workspaces' marks each come from their own document`() {
        respond = { workspace, _ ->
            val rows = if (workspace == WS) listOf(pipelineRow()) else emptyList()
            OK to envelope(document(workspace = workspace, pipelines = rows))
        }
        val source = source(serve(), ttlSeconds = 60)

        source.marksFor(principal(WorkspaceRole.AUTHOR)).markOf(PIPELINE) shouldBe TargetMark(TargetState.SAME, OWN)
        source.marksFor(principal(WorkspaceRole.AUTHOR, OTHER_WS)).markOf(PIPELINE) shouldBe ABSENT
    }

    @Test
    fun `case 6b - the crossed answer, another workspace's VALID document for this request, marks every node unknown`() {
        respond = { _, _ -> OK to envelope(document(workspace = OTHER_WS, templates = listOf(templateRow()))) }
        val marks = source(serve(), ttlSeconds = 60).marksFor(principal(WorkspaceRole.AUTHOR))

        marks.markOf(LISTED) shouldBe UNKNOWN
        marks.markOf(TEMPLATE) shouldBe UNKNOWN
        marks.markOf(PIPELINE) shouldBe UNKNOWN
        marks.markOf(API) shouldBe UNKNOWN
    }

    @Test
    fun `case 6c - the control, the same document answered for its own workspace, gives present and same`() {
        respond = { workspace, _ -> OK to envelope(document(workspace = workspace, templates = listOf(templateRow()))) }
        val marks = source(serve(), ttlSeconds = 60).marksFor(principal(WorkspaceRole.AUTHOR))

        marks.markOf(LISTED) shouldBe PRESENT
        marks.markOf(TEMPLATE) shouldBe TargetMark(TargetState.SAME, OWN)
    }

    // ---- the decision table: D1 ----

    @Test
    fun `case 7a - D1 status 500`() = assertAllUnknown(INTERNAL_ERROR to """{"error":{"code":"x.failed","message":"m"}}""")

    @Test
    fun `case 7b - D1 a 200 whose body is not JSON`() = assertAllUnknown(OK to "<html>not json</html>")

    @Test
    fun `case 7c - D1 a 200 whose data is an array`() = assertAllUnknown(OK to """{"schema_version":1,"correlation_id":"c","data":[]}""")

    @Test
    fun `case 7d - D1 a 200 whose data is null`() = assertAllUnknown(OK to """{"schema_version":1,"correlation_id":"c","data":null}""")

    @Test
    fun `case 7e - D1 datasources written null (the base's decode refuses it, M_2 e)`() =
        assertAllUnknown(OK to envelope(document().apply { putNull("datasources") }))

    @Test
    fun `case 7f - D1 the target stopped`() {
        val url = serve()
        server?.stop(0)
        val marks = source(url, ttlSeconds = 60).marksFor(principal(WorkspaceRole.AUTHOR))
        assertTriple(marks, UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN)
    }

    @Test
    fun `case 7g - after a failed probe, five more reads in the window make no further GET`() {
        respond = { _, _ -> INTERNAL_ERROR to """{"error":{"code":"x.failed","message":"m"}}""" }
        val source = source(serve(), ttlSeconds = 60)

        repeat(6) { source.marksFor(principal(WorkspaceRole.AUTHOR)).markOf(PIPELINE) shouldBe UNKNOWN }
        requests.get() shouldBe 1
    }

    // ---- D3: an older or unsupported target ----

    @Test
    fun `case 8a - D3 envelope_version removed`() = assertOlderTarget { it.remove("envelope_version") }

    @Test
    fun `case 8b - D3 envelope_version null`() = assertOlderTarget { it.putNull("envelope_version") }

    @Test
    fun `case 8c - D3 envelope_version 0`() = assertOlderTarget { it.put("envelope_version", 0) }

    @Test
    fun `case 8d - D3 envelope_version -1`() = assertOlderTarget { it.put("envelope_version", -1) }

    // ---- D4: envelope v1 without its families ----

    @Test
    fun `case 9a - D4 envelope v1 with families removed`() = assertAllUnknown(OK to envelope(document().apply { remove("families") }))

    @Test
    fun `case 9b - D4 envelope v1 with pipeline family removed`() {
        respond = { _, _ -> OK to envelope(document().apply { families().remove("pipeline") }) }
        val marks = authorMarks()
        marks.markOf(PIPELINE) shouldBe UNKNOWN
        marks.markOf(API) shouldBe TargetMark(TargetState.SAME, OWN)
    }

    @Test
    fun `case 9c - D4 envelope v1 with template family null`() =
        assertAllUnknown(OK to envelope(document().apply { families().putNull("template") }))

    @Test
    fun `case 9d - D4 envelope v1 with api_endpoint omitted - pipeline by row, api unknown, datasources by list`() {
        respond = { _, _ -> OK to envelope(document().apply { families().remove("api_endpoint") }) }
        assertTriple(authorMarks(), TargetMark(TargetState.SAME, OWN), UNKNOWN, PRESENT, ABSENT)
    }

    // ---- D5, D6 ----

    @Test
    fun `case 11b - D6a envelope v1 complete - pipeline and API by their rows`() {
        assertTriple(authorMarks(), TargetMark(TargetState.SAME, OWN), TargetMark(TargetState.SAME, OWN), PRESENT, ABSENT)
    }

    // ---- D7 to D9: the datasource list ----

    @Test
    fun `case 12a - D7 datasources removed - every datasource node unknown, the pipeline keeps its row's mark`() {
        respond = { _, _ -> OK to envelope(document().apply { remove("datasources") }) }
        val marks = authorMarks()
        marks.markOf(PIPELINE) shouldBe TargetMark(TargetState.SAME, OWN)
        marks.markOf(LISTED) shouldBe UNKNOWN
        marks.markOf(UNLISTED) shouldBe UNKNOWN
    }

    @Test
    fun `case 12b - D7a a null element - every datasource node unknown, D included, none absent, nothing thrown`() {
        respond = { _, _ -> OK to envelope(document().apply { (get("datasources") as ArrayNode).addNull() }) }
        val marks = authorMarks()
        marks.markOf(PIPELINE) shouldBe TargetMark(TargetState.SAME, OWN)
        marks.markOf(LISTED) shouldBe UNKNOWN
        marks.markOf(UNLISTED) shouldBe UNKNOWN
    }

    @Test
    fun `case 12c - D8 an empty list - every datasource node absent`() {
        respond = { _, _ -> OK to envelope(document(datasources = emptyList())) }
        val marks = authorMarks()
        marks.markOf(LISTED) shouldBe ABSENT
        marks.markOf(UNLISTED) shouldBe ABSENT
    }

    @Test
    fun `case 12d - D9 listed is present, unlisted is absent`() {
        val marks = authorMarks()
        marks.markOf(LISTED) shouldBe PRESENT
        marks.markOf(UNLISTED) shouldBe ABSENT
    }

    // ---- R-c to R-e: a family's rows ----

    @Test
    fun `case 13a - R-c one pipeline id in two EQUAL rows - that pipeline unknown, another pipeline keeps its mark`() =
        assertKeyUnknown(listOf(pipelineRow(), pipelineRow(), otherRow()))

    @Test
    fun `case 13b - R-c one pipeline id in two rows with different versions - highest version wins`() {
        respond =
            { _, _ -> OK to envelope(document(pipelines = listOf(pipelineRow(newest = OWN), pipelineRow(newest = OWN + 1), otherRow()))) }
        val marks = authorMarks()
        marks.markOf(PIPELINE) shouldBe TargetMark(TargetState.AHEAD, OWN + 1)
        marks.markOf(OTHER_PIPELINE) shouldBe TargetMark(TargetState.SAME, OWN)
    }

    @Test
    fun `case 13c - R-d version 0 - that pipeline unknown, the other keys by their rows`() =
        assertKeyUnknown(listOf(pipelineRow(newest = 0), otherRow()))

    @Test
    fun `case 13d - R-d a blank body_hash - that pipeline unknown, the other keys by their rows`() =
        assertKeyUnknown(listOf(pipelineRow(hash = ""), otherRow()))

    @Test
    fun `case 13e-1 - R-e pipelines holding a valid row and a JSON null - all unknown, nothing thrown`() {
        assertAllUnknown(
            OK to
                envelope(
                    document(pipelines = listOf(pipelineRow(), otherRow())).apply {
                        (families()["pipeline"]["stored_releases"] as ArrayNode).addNull()
                    },
                ),
        )
    }

    @Test
    fun `case 13e-2 - R-e pipelines holding a valid row and a row whose identity is blank - every pipeline unknown`() {
        respond = { _, _ -> OK to envelope(document(pipelines = listOf(pipelineRow(), otherRow(), pipelineRow(id = "")))) }
        assertFamilyUnknown(authorMarks())
    }

    // ---- identity, through the production path ----

    @Test
    fun `case 14a - a template is matched by its NAME - the row whose id is the template's name is same`() {
        respond = { workspace, _ -> OK to envelope(document(workspace = workspace, templates = listOf(templateRow()))) }
        authorMarks().markOf(TEMPLATE) shouldBe TargetMark(TargetState.SAME, OWN)
    }

    @Test
    fun `case 14b - a template is NOT matched by its entity id - a row whose id is that UUID leaves it absent`() {
        respond = { workspace, _ -> OK to envelope(document(workspace = workspace, templates = listOf(templateRow(id = TEMPLATE_UUID)))) }
        authorMarks().markOf(TEMPLATE) shouldBe ABSENT
    }

    @Test
    fun `case 15a - a pipeline is matched by its id - the same id under ANOTHER name is same (A26's rename)`() {
        respond = { _, _ -> OK to envelope(document(pipelines = listOf(pipelineRow(name = "acme/renamed")))) }
        authorMarks().markOf(PIPELINE) shouldBe TargetMark(TargetState.SAME, OWN)
    }

    @Test
    fun `case 15b - a pipeline is NOT matched by its name - another id under the same name leaves it absent`() {
        respond = { _, _ -> OK to envelope(document(pipelines = listOf(pipelineRow(id = OTHER_ID)))) }
        authorMarks().markOf(PIPELINE) shouldBe ABSENT
    }

    @Test
    fun `case 16a - an API is matched by its method and path - the GET and the POST siblings of one path each by their own row`() {
        respond = { _, _ ->
            OK to envelope(document(endpoints = listOf(endpointRow("GET", newest = OWN), endpointRow("POST", newest = OWN + 2))))
        }
        val marks = authorMarks()
        marks.markOf(API) shouldBe TargetMark(TargetState.SAME, OWN)
        marks.markOf(API_POST) shouldBe TargetMark(TargetState.AHEAD, OWN + 2)
    }

    @Test
    fun `case 16b - a legacy row whose stored path holds a space is matched by no node of another path`() {
        respond = { _, _ -> OK to envelope(document(endpoints = listOf(endpointRow("GET", path = "/a b", newest = OWN)))) }
        val marks = authorMarks()
        marks.markOf(API) shouldBe ABSENT
        marks.markOf(API_POST) shouldBe ABSENT
        marks.markOf(apiNode("/a")) shouldBe ABSENT
    }

    @Test
    fun `case 17 - a datasource is matched by the exact string - Sales listed does not make sales present`() {
        respond = { _, _ -> OK to envelope(document(datasources = listOf("Sales"))) }
        authorMarks().markOf(datasourceNode("sales")) shouldBe ABSENT
    }

    // ---- the decision function alone: a Present the test builds (the witnesses of P21 and P22) ----

    @Test
    fun `case 18a - D4 on a built value - an EMPTY pipeline list with no evidence that it was sent is unknown`() {
        val present = built(pipelines = emptyList(), releaseLists = FAMILY_KEYS - "pipeline")
        targetMarksOf(present, WS).markOf(PIPELINE) shouldBe UNKNOWN
    }

    @Test
    fun `case 18b - R-b on a built value - a SENT empty pipeline list is absent`() {
        val present = built(pipelines = emptyList(), releaseLists = FAMILY_KEYS)
        targetMarksOf(present, WS).markOf(PIPELINE) shouldBe ABSENT
    }

    @Test
    fun `case 19a - R-e on a built value - a second row whose id is blank makes the pipeline with the valid row unknown`() {
        val present = built(pipelines = listOf(pipelineRow(), pipelineRow(id = "")), releaseLists = FAMILY_KEYS)
        targetMarksOf(present, WS).markOf(PIPELINE) shouldBe UNKNOWN
    }

    @Test
    fun `case 19b - the control - without that row the pipeline is same`() {
        val present = built(pipelines = listOf(pipelineRow()), releaseLists = FAMILY_KEYS)
        targetMarksOf(present, WS).markOf(PIPELINE) shouldBe TargetMark(TargetState.SAME, OWN)
    }

    @Test
    fun `case 6d - a Present for another workspace, with no client in front, marks every node unknown`() {
        val own = built(pipelines = listOf(pipelineRow()), releaseLists = FAMILY_KEYS)
        val foreign = own.copy(inventory = own.inventory.copy(workspace = OTHER_WS))
        val marks = targetMarksOf(foreign, WS)

        marks.markOf(PIPELINE) shouldBe UNKNOWN
        marks.markOf(LISTED) shouldBe UNKNOWN
        marks.markOf(TEMPLATE) shouldBe UNKNOWN
        marks.markOf(API) shouldBe UNKNOWN
    }

    // ---- assertions ----

    private fun assertAllUnknown(answer: Pair<Int, String>) {
        respond = { _, _ -> answer }
        assertTriple(authorMarks(), UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN)
    }

    /** The pipeline node first, then the API node, then the listed and the unlisted datasource; none may be absent unless asked. */
    private fun assertTriple(
        marks: TargetMarks,
        pipeline: TargetMark,
        api: TargetMark,
        listed: TargetMark,
        unlisted: TargetMark,
    ) {
        marks.markOf(PIPELINE) shouldBe pipeline
        marks.markOf(API) shouldBe api
        marks.markOf(LISTED) shouldBe listed
        marks.markOf(UNLISTED) shouldBe unlisted
    }

    private fun assertOlderTarget(edit: (ObjectNode) -> Unit) {
        respond = { _, _ -> OK to envelope(document().apply(edit)) }
        assertTriple(authorMarks(), UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN)
    }

    private fun assertKeyUnknown(rows: List<PromotionWire.StoredRelease>) {
        respond = { _, _ -> OK to envelope(document(pipelines = rows)) }
        val marks = authorMarks()
        marks.markOf(PIPELINE) shouldBe UNKNOWN
        marks.markOf(PIPELINE) shouldNotBe ABSENT
        marks.markOf(OTHER_PIPELINE) shouldBe TargetMark(TargetState.SAME, OWN)
    }

    private fun assertFamilyUnknown(marks: TargetMarks) {
        marks.markOf(PIPELINE) shouldBe UNKNOWN
        marks.markOf(OTHER_PIPELINE) shouldBe UNKNOWN
        withClue("other families keep their own outcome") { marks.markOf(API) shouldBe TargetMark(TargetState.SAME, OWN) }
    }

    // ---- fixtures ----

    private fun authorMarks(): TargetMarks = source(serve(), ttlSeconds = 60).marksFor(principal(WorkspaceRole.AUTHOR))

    private fun source(
        baseUrl: String,
        ttlSeconds: Long,
    ) = PromotionTargetMarks(client(baseUrl, ttlSeconds))

    private fun client(
        baseUrl: String,
        ttlSeconds: Long,
    ) = PromotionTargetClient(
        PromotionProperties(
            target = PromotionProperties.Target(baseUrl = baseUrl, serverKey = "sender-side-secret"),
            inventoryCacheTtlSeconds = ttlSeconds,
        ),
        meterRegistry = registry,
        nowNanos = { now },
    ).also { clients += it }

    private fun unconfigured() =
        PromotionTargetMarks(
            PromotionTargetClient(
                PromotionProperties(target = PromotionProperties.Target(baseUrl = null), inventoryCacheTtlSeconds = 60),
                meterRegistry = registry,
                nowNanos = { now },
            ).also { clients += it },
        )

    private fun probes(): Double =
        registry
            .find(PromotionTargetClient.LENS_INVENTORY_METRIC)
            .counters()
            .sumOf { it.count() }

    /** The counting stub: [respond] answers each inventory request by its workspace and its index. */
    private fun serve(): String {
        server?.let { return "http://127.0.0.1:${it.address.port}" }
        val started = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        started.createContext("/api/v1/promotion/inventory") { exchange ->
            val index = requests.getAndIncrement()
            val workspace =
                java.net.URLDecoder.decode(
                    exchange.requestURI.rawQuery
                        .split('&')
                        .first { it.startsWith("workspace=") }
                        .removePrefix("workspace="),
                    Charsets.UTF_8,
                )
            val (status, body) = respond(workspace, index)
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        started.start()
        server = started
        return "http://127.0.0.1:${started.address.port}"
    }

    /** A VALID envelope v1 inventory of [workspace]: the product's type through the product's mapper. */
    @Suppress("LongParameterList") // one parameter per list a case varies
    private fun document(
        workspace: String = WS,
        pipelines: List<PromotionWire.StoredRelease> = listOf(pipelineRow(), otherRow()),
        templates: List<PromotionWire.StoredRelease> = emptyList(),
        endpoints: List<PromotionWire.StoredRelease> = listOf(endpointRow("GET", newest = OWN)),
        datasources: List<String> = listOf(LISTED_NAME),
    ): ObjectNode =
        MAPPER.valueToTree(
            PromotionWire.Inventory(
                envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                deployment = "uat",
                authoringEnabled = false,
                workspace = workspace,
                datasources = datasources,
                families =
                    linkedMapOf(
                        "template" to PromotionWire.FamilyInventory(storedReleases = templates),
                        "parameter_set" to PromotionWire.FamilyInventory(),
                        "pipeline" to PromotionWire.FamilyInventory(storedReleases = pipelines),
                        "visualization" to PromotionWire.FamilyInventory(),
                        "dashboard" to PromotionWire.FamilyInventory(),
                        "api_endpoint" to PromotionWire.FamilyInventory(storedReleases = endpoints),
                    ),
            ),
        )

    private fun ObjectNode.families(): ObjectNode = get("families") as ObjectNode

    private fun envelope(data: ObjectNode): String =
        MAPPER.writeValueAsString(
            MAPPER
                .createObjectNode()
                .put("schema_version", 1)
                .put("correlation_id", "c")
                .set<ObjectNode>("data", data),
        )

    /** A `Present` the TEST builds: envelope v1, every family there, the [pipelines] list as given, `sentMembers` complete. */
    private fun built(
        pipelines: List<PromotionWire.StoredRelease>,
        releaseLists: Set<String>,
    ) = PromotionTargetClient.CachedInventory.Present(
        PromotionWire.Inventory(
            envelopeVersion = PromotionWire.ENVELOPE_VERSION,
            deployment = "uat",
            authoringEnabled = false,
            workspace = WS,
            datasources = listOf(LISTED_NAME),
            families =
                linkedMapOf(
                    "template" to PromotionWire.FamilyInventory(),
                    "parameter_set" to PromotionWire.FamilyInventory(),
                    "pipeline" to PromotionWire.FamilyInventory(storedReleases = pipelines),
                    "visualization" to PromotionWire.FamilyInventory(),
                    "dashboard" to PromotionWire.FamilyInventory(),
                    "api_endpoint" to PromotionWire.FamilyInventory(),
                ),
        ),
        sentMembers = setOf("envelope_version", "datasources", "families"),
        sentReleaseLists = releaseLists,
    )

    private fun principal(
        role: WorkspaceRole,
        workspace: String = WS,
    ) = AuthenticatedPrincipal(
        UUID.fromString("00000000-0000-4000-8000-0000000008a1"),
        "member@example.test",
        "Member",
        AuthMethod.OIDC,
        workspace = WorkspaceContext(WS_ID, workspace, role = role),
    )

    /** A super admin as sign-in builds one: `superAdmin` from the user row, the context of `WorkspaceContext.superAdminOver`. */
    private fun superAdmin() =
        AuthenticatedPrincipal(
            UUID.fromString("00000000-0000-4000-8000-0000000008a2"),
            "root@example.test",
            "Root",
            AuthMethod.OIDC,
            superAdmin = true,
            workspace = WorkspaceContext.superAdminOver(WS_ID, WS, explicitRole = null),
        )

    private companion object {
        const val OK = 200
        const val INTERNAL_ERROR = 500
        const val WS = "acme"
        const val OTHER_WS = "finance"
        val WS_ID: UUID = UUID.fromString("00000000-0000-4000-8000-000000000888")
        const val OWN = 2
        const val HASH = "0000000000000000000000000000000000000000000000000000000000000888"
        const val PIPELINE_ID = "11111111-1111-4111-8111-111111111111"
        const val OTHER_ID = "22222222-2222-4222-8222-222222222222"
        const val TEMPLATE_UUID = "33333333-3333-4333-8333-333333333333"
        const val TEMPLATE_NAME = "acme/q.sql"
        const val API_PATH = "/acme/orders/{region}"
        const val LISTED_NAME = "D"
        val FAMILY_KEYS = setOf("template", "parameter_set", "pipeline", "visualization", "dashboard", "api_endpoint")
        val MAPPER = PipelineJson.objectMapper()

        val UNKNOWN = TargetMark(TargetState.UNKNOWN, null)
        val ABSENT = TargetMark(TargetState.ABSENT, null)
        val PRESENT = TargetMark(TargetState.PRESENT, null)

        val PIPELINE = releasedNode(FamilyKey.PIPELINE, PIPELINE_ID, "acme/orders")
        val OTHER_PIPELINE = releasedNode(FamilyKey.PIPELINE, OTHER_ID, "acme/other")
        val TEMPLATE = releasedNode(FamilyKey.TEMPLATE, TEMPLATE_UUID, TEMPLATE_NAME)
        val API = apiNode(API_PATH)
        val API_POST = apiNode("POST $API_PATH")
        val LISTED = datasourceNode(LISTED_NAME)
        val UNLISTED = datasourceNode("E")

        fun pipelineRow(
            id: String = PIPELINE_ID,
            name: String = "acme/orders",
            newest: Int = OWN,
            hash: String = HASH,
        ) = PromotionWire.StoredRelease(
            identity = listOf(id),
            name = name,
            version = newest,
            bodyHash = hash,
            formatVersion = 1,
            visibility = PromotionWire.VISIBILITY_ELIGIBLE,
            currentVersion = newest,
            pointerState = PromotionWire.POINTER_RELEASED,
        )

        fun otherRow() =
            PromotionWire.StoredRelease(
                identity = listOf(OTHER_ID),
                name = "acme/other",
                version = OWN,
                bodyHash = HASH,
                formatVersion = 1,
                visibility = PromotionWire.VISIBILITY_ELIGIBLE,
                currentVersion = OWN,
                pointerState = PromotionWire.POINTER_RELEASED,
            )

        fun templateRow(id: String = TEMPLATE_NAME) =
            PromotionWire.StoredRelease(
                identity = listOf(id),
                name = TEMPLATE_NAME,
                version = OWN,
                bodyHash = HASH,
                formatVersion = 1,
                visibility = PromotionWire.VISIBILITY_ELIGIBLE,
                currentVersion = OWN,
                pointerState = PromotionWire.POINTER_RELEASED,
            )

        fun endpointRow(
            method: String,
            path: String = API_PATH,
            newest: Int,
        ) = PromotionWire.StoredRelease(
            identity = listOf(path, method),
            name = path,
            version = newest,
            bodyHash = HASH,
            formatVersion = 1,
            visibility = PromotionWire.VISIBILITY_ELIGIBLE,
            currentVersion = newest,
            pointerState = PromotionWire.POINTER_RELEASED,
        )

        fun apiNode(name: String): Node = releasedNode(FamilyKey.API_ENDPOINT, UUID.nameUUIDFromBytes(name.toByteArray()).toString(), name)

        /** A RESOLVED, RELEASED node of [family] at [OWN] with [HASH] — built as `DependencyTreeProjectionTest` builds one. */
        fun releasedNode(
            family: FamilyKey,
            entityId: String,
            name: String,
        ): Node =
            Node(
                nodeId = "n0",
                identity = ResolvedIdentity(family, OwnerScope.Workspace(WS_ID), entityId, OWN),
                requestedAddress = ObjectAddress(family, LookupScope(WS_ID), name),
                requestedSelector = Selector.ExactVersion(OWN),
                name = name,
                displayName = null,
                subtype = null,
                versionInfo = VersionInfo.Artifact(OWN),
                resolution = Resolution.RESOLVED,
                lifecycle = Lifecycle.RELEASED,
                operational = null,
                capabilities = FamilyKey.PRODUCTION[family] ?: Capabilities.NONE,
                currentVersion = OWN,
                bodyHash = HASH,
                generation = null,
                observations = emptyList(),
            )

        fun datasourceNode(name: String): Node =
            Node(
                nodeId = "n1",
                identity = ResolvedIdentity(FamilyKey.DATASOURCE, OwnerScope.Deployment, name, null),
                requestedAddress = ObjectAddress(FamilyKey.DATASOURCE, LookupScope(WS_ID), name),
                requestedSelector = Selector.Entity,
                name = name,
                displayName = null,
                subtype = null,
                versionInfo = VersionInfo.Unversioned,
                resolution = Resolution.RESOLVED,
                lifecycle = null,
                operational = Operational.Datasource(false),
                capabilities = FamilyKey.PRODUCTION.getValue(FamilyKey.DATASOURCE),
                currentVersion = null,
                bodyHash = null,
                generation = null,
                observations = emptyList(),
            )
    }
}
