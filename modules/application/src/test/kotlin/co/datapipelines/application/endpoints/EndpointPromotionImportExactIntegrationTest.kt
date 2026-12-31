package co.datapipelines.application.endpoints

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.Node
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.PipelineService
import co.datapipelines.pipeline.PipelineSettings
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * #1040, level 2 (promotion-tree-walk R8 (c), (d), R7.3) — the step import's checks of a release the target lacks, called
 * directly against real PostgreSQL inside a transaction the test opens: the timeout taken as sent and refused outside
 * this target's two bounds (never clamped, O16), the pin validated as a native save validates it (RELEASED only, for the
 * route's method), the hash recomputed from the four fields, and the version-taken refusal's words. Anything refused
 * stores nothing, and the receiver's one transaction rolls every write back on a later refusal.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EndpointPromotionImportExactIntegrationTest {
    private lateinit var jdbc: NamedParameterJdbcTemplate
    private lateinit var receiverTransaction: TransactionTemplate
    private lateinit var endpoints: PublishedEndpointRepository
    private lateinit var versions: PublishedEndpointVersionRepository
    private lateinit var pipelineRepository: PipelineRepository
    private val pipelines = mockk<PipelineService>()
    private var userId: UUID = UUID.randomUUID()
    private var workspaceId: UUID = UUID.randomUUID()

    @BeforeAll
    fun wire() {
        val dataSource = SharedPostgres.dataSource()
        jdbc = NamedParameterJdbcTemplate(dataSource)
        receiverTransaction = TransactionTemplate(DataSourceTransactionManager(dataSource))
        endpoints = PublishedEndpointRepository(jdbc)
        versions = PublishedEndpointVersionRepository(jdbc)
        pipelineRepository = PipelineRepository(jdbc)
    }

    @BeforeEach
    fun seed() {
        SharedPostgres.ownerJdbc.execute("TRUNCATE auth_identity_bindings, auth_identities, users CASCADE")
        userId = UUID.randomUUID()
        workspaceId = UUID.randomUUID()
        SharedPostgres.insertHumanUser(
            jdbc,
            id = userId,
            email = "u$userId@example.com",
            displayName = "T",
            provider = "google",
            providerSubject = "sub-$userId",
        )
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name, created_by) VALUES (:id, :name, 'W', :owner)",
            mapOf("id" to workspaceId, "name" to "w_${workspaceId.toString().replace("-", "")}", "owner" to userId),
        )
        every { pipelines.findExecutable(any(), any(), any(), any()) } answers {
            val record = thirdArg<PipelineRecord>()
            PipelineService.ExecutablePipeline(record, arg(3), "{}", body(record.name))
        }
        // v1 RELEASED, v2 RELEASED, v3 RELEASED (current), v4 DRAFT — hashes seed-0 … seed-3.
        pipeline(
            current = 3,
            PipelineVersionStatus.RELEASED,
            PipelineVersionStatus.RELEASED,
            PipelineVersionStatus.RELEASED,
            PipelineVersionStatus.DRAFT,
        )
    }

    @Test
    fun `a POST route is stored at the sent number on the sent pin - not this deployment's current - beside its GET sibling`() {
        receiverTransaction.execute { receive(release(EndpointMethod.GET, 1, pinned = 3)) }

        receiverTransaction.execute { receive(release(EndpointMethod.POST, 4, pinned = 2)) }

        val post = endpoints.findByPath(PATH, EndpointMethod.POST).shouldNotBeNull()
        val stored = versions.find(post.id, 4).shouldNotBeNull()
        withClue("pinned exactly to v2 although this deployment's current is v3, at the SENT number 4") {
            stored.body.pipelineVersion shouldBe 2
        }
        stored.status shouldBe PipelineVersionStatus.RELEASED
        pointer(post.id) shouldBe 4
        withClue("the GET sibling at the same path is its own route, untouched") {
            val get = endpoints.findByPath(PATH, EndpointMethod.GET).shouldNotBeNull()
            versions
                .find(get.id, 1)
                .shouldNotBeNull()
                .body.pipelineVersion shouldBe 3
            versionCount() shouldBe 2
        }
    }

    /**
     * The bounds are read for a release the target LACKS only: a release stored at 60 under 1..300 is, under 1..30, the
     * same stored row (the receiver's `unchanged`) and is never landed again.
     */
    @Test
    fun `a release stored at 60 under bounds 1 to 300 is unchanged under bounds 1 to 30 and its row untouched`() {
        val sixty = release(EndpointMethod.GET, 1, pinned = 2, timeout = 60)
        receiverTransaction.execute { receive(sixty, bounds = 300) }
        val before = rows()

        val narrow = importer(maxSeconds = 30)
        narrow.refuseHashMismatch(sixty)
        val stored = narrow.storedAt(workspaceId, EndpointMethod.GET, PATH, 1).shouldNotBeNull()

        withClue("the receiver classifies by the stored row: RELEASED with the sent hash is unchanged, nothing is landed") {
            stored shouldBe EndpointPromotionImport.StoredAt(released = true, bodyHash = sixty.bodyHash)
        }
        rows() shouldBe before
    }

    @Test
    fun `a new release outside this target's bounds is refused with its value and both bounds and stores nothing`() {
        val cases =
            listOf(Triple(31, 30, "above a narrow maximum"), Triple(301, 300, "above the maximum"), Triple(0, 300, "below the minimum"))
        cases.forEach { (timeout, maximum, label) ->
            withClue(label) {
                val refused =
                    shouldThrow<DatapipelinesException> {
                        receiverTransaction.execute {
                            receive(
                                release(EndpointMethod.GET, 1, pinned = 2, timeout = timeout),
                                bounds = maximum,
                            )
                        }
                    }
                refused.code shouldBe PipelineErrorCodes.Endpoint.PROMOTION_TIMEOUT_OUT_OF_BOUNDS
                refused.details["timeout_seconds"] shouldBe timeout
                refused.details["minimum"] shouldBe 1
                refused.details["maximum"] shouldBe maximum
                refused.details["path"] shouldBe PATH
                refused.details["method"] shouldBe "GET"
                refused.details["version"] shouldBe 1
                entityCount() shouldBe 0
                versionCount() shouldBe 0
            }
        }
    }

    @Test
    fun `a pin the native save would refuse is refused and stores nothing`() {
        val cases =
            listOf(
                "the version is a DRAFT here" to 4 to PipelineErrorCodes.Endpoint.PIPELINE_VERSION_NOT_ELIGIBLE,
                "the version is absent here" to 9 to PipelineErrorCodes.Endpoint.PIPELINE_VERSION_NOT_FOUND,
            )
        cases.forEach { (labelled, code) ->
            val (label, pinned) = labelled
            listOf(EndpointMethod.GET, EndpointMethod.DELETE).forEach { method ->
                withClue("$label, $method") {
                    shouldThrow<DatapipelinesException> {
                        receiverTransaction.execute { receive(release(method, 1, pinned = pinned)) }
                    }.code shouldBe code
                    entityCount() shouldBe 0
                }
            }
        }
    }

    @Test
    fun `a release whose content changed after its hash was taken is refused before anything is read`() {
        val sent = release(EndpointMethod.POST, 1, pinned = 2)
        val changed = sent.copy(body = sent.body.copy(description = "changed after the hash"))

        importer().refuseHashMismatch(sent)
        val refused = shouldThrow<DatapipelinesException> { importer().refuseHashMismatch(changed) }

        refused.code shouldBe PipelineErrorCodes.Endpoint.PROMOTION_HASH_MISMATCH
        refused.details shouldBe mapOf("path" to PATH, "method" to "POST", "version" to 1)
        entityCount() shouldBe 0
    }

    /** O11 — the version-taken refusal: its reason, the route, the two ways on, and never "delete". */
    @Test
    fun `the version-taken refusal names the route and the two ways on and never says delete`() {
        val refused = importer().conflict(release(EndpointMethod.PUT, 7, pinned = 2))

        refused.code shouldBe PipelineErrorCodes.Endpoint.VERSION_CONFLICT
        refused.details shouldBe mapOf("reason" to "version_taken", "path" to PATH, "method" to "PUT", "version" to 7)
        refused.message.shouldNotBeNull().let {
            it shouldContain "Version 7 of the API PUT $PATH"
            it shouldContain "publish the API at a new path on the source"
            it shouldContain "rebuild the target empty"
            it.lowercase() shouldNotContain "delete"
        }
    }

    /** R8 (b) — the missing-dependency refusal: the route, the pinned name and number, "promote it first", never "delete". */
    @Test
    fun `the missing pipeline version refusal names the route and the pin and says promote it first`() {
        val refused = importer().missingPipelineVersion(release(EndpointMethod.GET, 4, pinned = 9))

        refused.code shouldBe PipelineErrorCodes.Endpoint.PIPELINE_VERSION_NOT_FOUND
        refused.details shouldBe
            mapOf("path" to PATH, "method" to "GET", "version" to 4, "pipeline" to PIPELINE, "pipeline_version" to 9)
        refused.message.shouldNotBeNull().let {
            it shouldContain "Release 4 of the API GET $PATH pins pipeline '$PIPELINE' at version 9"
            it shouldContain "Promote it first"
            it.lowercase() shouldNotContain "delete"
        }
        entityCount() shouldBe 0
    }

    @Test
    fun `a landed release is rolled back with the receiver's transaction when a later entry fails`() {
        receiverTransaction.execute { receive(release(EndpointMethod.POST, 1, pinned = 2)) }
        shouldThrow<IllegalStateException> {
            receiverTransaction.execute {
                receive(release(EndpointMethod.POST, 2, pinned = 3))
                withClue("non-vacuity: inside the transaction the new version exists") { versionCount() shouldBe 2 }
                error("injected: the next step entry failed")
            }
        }
        val post = endpoints.findByPath(PATH, EndpointMethod.POST).shouldNotBeNull()
        pointer(post.id) shouldBe 1
        versionCount() shouldBe 1
    }

    /** The receiver's save of releases the target lacks, in its order (see `EndpointPromotionImportIntegrationTest`). */
    private fun receive(
        release: EndpointPromotionImport.Release,
        bounds: Int = 300,
    ) {
        val importer = importer(maxSeconds = bounds)
        val parsed = importer.parse(release.path)
        if (importer.storedRoute(workspaceId, release.method, release.path) == null) {
            importer.createRoute(workspaceId, parsed, release, userId)
        }
        importer.land(workspaceId, parsed, release, userId)
        importer.setPointerIfNone(workspaceId, release)
    }

    private fun release(
        method: EndpointMethod,
        number: Int,
        pinned: Int,
        timeout: Int = 30,
    ): EndpointPromotionImport.Release {
        val body = EndpointVersionBody(PIPELINE, pinned, timeout, "")
        return EndpointPromotionImport.Release(method, PATH, number, versions.hashOf(body), body)
    }

    private fun rows(): List<Map<String, Any?>> =
        jdbc.queryForList(
            "SELECT v.* FROM published_endpoint_versions v JOIN published_endpoints e ON e.id = v.endpoint_id " +
                "WHERE e.workspace_id = :ws ORDER BY v.endpoint_id, v.version",
            mapOf("ws" to workspaceId),
        )

    // ------------------------------------------------------------------------- helpers

    private fun importer(maxSeconds: Int = 300) =
        EndpointPromotionImport(
            endpoints = endpoints,
            versions = versions,
            pipelines = pipelineRepository,
            pins =
                EndpointPinValidator(
                    pipelineRepository = pipelineRepository,
                    pipelines = pipelines,
                    readOnlyRule = ReadOnlyPipelineRule(PipelineResolver { _, _, _ -> null }, MAX_DEPTH),
                    authoring = AuthoringGuard(false),
                ),
            registry = EndpointRegistry(endpoints),
            timeouts = EndpointPublishService.TimeoutBounds(defaultSeconds = 30, minSeconds = 1, maxSeconds = maxSeconds),
        )

    private fun pipeline(
        current: Int,
        vararg statuses: PipelineVersionStatus,
    ) {
        val id = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO pipelines (id, name, display_name, owner_id, current_version, workspace_id)" +
                " VALUES (:id, :name, 'P', :owner, :current, :ws)",
            mapOf("id" to id, "name" to PIPELINE, "owner" to userId, "current" to current, "ws" to workspaceId),
        )
        statuses.forEachIndexed { index, status ->
            jdbc.update(
                "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at)" +
                    " VALUES (:id, :version, CAST('{}' AS jsonb), :hash, :status, :owner," +
                    " CASE WHEN :status <> 'DRAFT' THEN CAST(:owner AS UUID) END, CASE WHEN :status <> 'DRAFT' THEN NOW() END)",
                mapOf("id" to id, "version" to index + 1, "hash" to "seed-$index", "status" to status.name, "owner" to userId),
            )
        }
    }

    private fun body(name: String) =
        Pipeline(
            schemaVersion = Pipeline.SUPPORTED_SCHEMA_VERSION,
            name = name,
            displayName = "P",
            description = "",
            settings = PipelineSettings(),
            parameters = emptyMap(),
            nodes =
                listOf(
                    Node(
                        id = "apply",
                        description = "",
                        type = NodeType.DQL,
                        source = "pg",
                        template = TemplateRef("test/apply.sql", 1),
                        output = NodeOutput.Caller,
                        dependsOn = emptyList(),
                    ),
                ),
        )

    private fun pointer(id: UUID): Int? =
        jdbc.queryForObject("SELECT current_version FROM published_endpoints WHERE id = :id", mapOf("id" to id), Int::class.javaObjectType)

    private fun count(sql: String): Int = jdbc.queryForObject(sql, mapOf("ws" to workspaceId), Int::class.java).shouldNotBeNull()

    private fun entityCount() = count("SELECT COUNT(*) FROM published_endpoints WHERE workspace_id = :ws")

    private fun versionCount() =
        count(
            "SELECT COUNT(*) FROM published_endpoint_versions v JOIN published_endpoints e ON e.id = v.endpoint_id " +
                "WHERE e.workspace_id = :ws",
        )

    private companion object {
        const val MAX_DEPTH = 5
        const val PIPELINE = "acme/rides/apply"
        const val PATH = "/acme/v1/applications"
    }
}
