package co.datapipelines.application.endpoints

import co.datapipelines.application.SharedPostgres
import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.Node
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineErrorCodes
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
 * #786 §F.2, level 2 (promotion-tree-walk D4, R7, R8) — the receiver-only import of a promoted API, against real
 * PostgreSQL, called directly inside a transaction the test opens (the receiver's one transaction). A promotion receiver
 * is authoring-DISABLED, so the native creation refuses there ([EndpointPublishService.create] →
 * `endpoint.authoring_disabled`); [EndpointPromotionImport] is the one path that still writes the API: every release
 * under the number the step SENT, with the hash it sent, the route created once from the HIGHEST release the step adds,
 * the pointer set only when the route has none. Nothing here chooses a number.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EndpointPromotionImportIntegrationTest {
    private lateinit var jdbc: NamedParameterJdbcTemplate
    private lateinit var receiverTransaction: TransactionTemplate
    private lateinit var endpoints: PublishedEndpointRepository
    private lateinit var versions: PublishedEndpointVersionRepository
    private lateinit var pipelineRepository: PipelineRepository
    private val pipelines = mockk<PipelineService>()
    private var userId: UUID = UUID.randomUUID()
    private var workspaceId: UUID = UUID.randomUUID()

    /** The receiver's deployment: authoring is OFF, by construction of a promotion receiver. */
    private val authoring = AuthoringGuard(false)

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
            val record = thirdArg<co.datapipelines.pipeline.PipelineRecord>()
            PipelineService.ExecutablePipeline(record, arg(3), "{}", readOnlyBody(record.name))
        }
    }

    @Test
    fun `on an authoring-disabled target the native create refuses while the import stores the sent numbers exactly`() {
        pipeline("acme/rides/daily", current = 3, RELEASED, RELEASED, RELEASED)
        withClue("the native creation path (REST and MCP share it) is an authoring operation: refused here") {
            shouldThrow<DatapipelinesException> {
                publishing().create(principal(), PATH, "acme/rides/daily", 3, 45, "Daily rides")
            }.code shouldBe PipelineErrorCodes.Endpoint.AUTHORING_DISABLED
            entityCount() shouldBe 0
        }
        receiverTransaction.execute { receive(release(1, "acme/rides/daily", 1), release(2, "acme/rides/daily", 2)) }

        receiverTransaction.execute { receive(release(3, "acme/rides/daily", 2), release(5, "acme/rides/daily", 3)) }

        val route = endpoints.findByPath(PATH, EndpointMethod.GET).shouldNotBeNull()
        withClue("a route holding 1 and 2 received 3 and 5: exactly 1, 2, 3, 5 - no hole repaired, no number chosen") {
            storedNumbers(route.id) shouldBe listOf(1, 2, 3, 5)
        }
        listOf(3 to 2, 5 to 3).forEach { (number, pinned) ->
            val stored = versions.find(route.id, number).shouldNotBeNull()
            stored.status shouldBe PipelineVersionStatus.RELEASED
            withClue("the stored hash of release $number is the sent body_hash") {
                stored.bodyHash shouldBe release(number, "acme/rides/daily", pinned).bodyHash
            }
        }
        withClue("the first step set the pointer to its highest; the second found one and left it") { pointer(route.id) shouldBe 2 }
        withClue("E.2: no path leaves a version-less entity behind") { versionLess() shouldBe 0 }
    }

    /**
     * Point 2's hash of an UNSTORED body and the insert's stored hash are the ONE expression's two callers: for one fixed
     * body they answer the same value (the expression's oracle is `EndpointVersionBodyHashIntegrationTest`).
     */
    @Test
    fun `the hash of an unstored body equals the hash the insert stored for the same four fields`() {
        pipeline("acme/rides/daily", current = 1, RELEASED)
        val body = EndpointVersionBody("acme/rides/daily", 1, 45, "Daily rides")
        val unstored = versions.hashOf(body)

        receiverTransaction.execute { receive(EndpointPromotionImport.Release(EndpointMethod.GET, PATH, 1, unstored, body)) }

        val route = endpoints.findByPath(PATH, EndpointMethod.GET).shouldNotBeNull()
        versions.find(route.id, 1).shouldNotBeNull().bodyHash shouldBe unstored
        unstored shouldBe sharedHash(body)
    }

    @Test
    fun `a created route's three older columns are the highest added release's`() {
        val first = pipeline("acme/rides/first", current = 1, RELEASED)
        val second = pipeline("acme/rides/second", current = 1, RELEASED)
        val one = EndpointVersionBody("acme/rides/first", 1, 20, "one")
        val two = EndpointVersionBody("acme/rides/second", 1, 40, "two")

        receiverTransaction.execute {
            receive(
                EndpointPromotionImport.Release(EndpointMethod.GET, PATH, 1, versions.hashOf(one), one),
                EndpointPromotionImport.Release(EndpointMethod.GET, PATH, 2, versions.hashOf(two), two),
            )
        }

        val columns =
            jdbc.queryForMap(
                "SELECT pipeline_id, timeout_seconds, description FROM published_endpoints WHERE workspace_id = :ws",
                mapOf("ws" to workspaceId),
            )
        withClue("release 2 is the highest the step added: its pipeline, timeout and description, never release 1's") {
            columns["pipeline_id"] shouldBe second
            columns["timeout_seconds"] shouldBe 40
            columns["description"] shouldBe "two"
        }
        withClue("non-vacuity: the two releases pin two pipelines") { (first == second) shouldBe false }
    }

    @Test
    fun `the pointer is set only when the route has none`() {
        pipeline("acme/rides/daily", current = 2, RELEASED, RELEASED)
        val importer = importer()
        val created =
            receiverTransaction.execute {
                val first = release(1, "acme/rides/daily", 1)
                importer.createRoute(workspaceId, importer.parse(PATH), first, userId)
                importer.land(workspaceId, importer.parse(PATH), first, userId)
                importer.setPointerIfNone(workspaceId, first)
            }
        created shouldBe true
        val again =
            receiverTransaction.execute {
                val second = release(2, "acme/rides/daily", 2)
                importer.land(workspaceId, importer.parse(PATH), second, userId)
                importer.setPointerIfNone(workspaceId, second)
            }
        again shouldBe false
        val route = endpoints.findByPath(PATH, EndpointMethod.GET).shouldNotBeNull()
        withClue("O13: an existing pointer is never moved by promotion") { pointer(route.id) shouldBe 1 }
        importer.servingVersion(workspaceId, EndpointMethod.GET, PATH) shouldBe 1
    }

    @Test
    fun `a highest release whose pinned name resolves to no pipeline creates no route`() {
        val importer = importer()

        receiverTransaction.execute {
            importer.createRoute(workspaceId, importer.parse(PATH), release(1, "acme/rides/absent", 1), userId)
        }

        entityCount() shouldBe 0
        importer.storedRoute(workspaceId, EndpointMethod.GET, PATH) shouldBe null
    }

    @Test
    fun `a failure later in the receiver's transaction rolls the route and its releases back`() {
        pipeline("acme/rides/rollback", current = 1, RELEASED)
        val injected =
            shouldThrow<IllegalStateException> {
                receiverTransaction.execute {
                    receive(release(1, "acme/rides/rollback", 1), release(2, "acme/rides/rollback", 1))
                    withClue("non-vacuity: inside the transaction the rows exist") {
                        entityCount() shouldBe 1
                        versionCount() shouldBe 2
                    }
                    error("injected: the next step entry failed")
                }
            }
        injected.message shouldBe "injected: the next step entry failed"
        entityCount() shouldBe 0
        versionCount() shouldBe 0
    }

    /**
     * What the NEXT inventory reads of the routes these imports stored (§A, the API family's grouped read): one row per route
     * with a RELEASED version, T and its stored hash, the pointer word and the served release, in the order of the path's
     * bytes and then the method's — never the route key's order, which would put the POST under `/acme/v1/a` last. The
     * planner's numbers of a route are its RELEASED versions, ascending, named by the route key.
     */
    @Test
    fun `the routes the imports stored read back as the next inventory reads them - T, its hash, the pointer word, path then method`() {
        val pipelineId = pipeline("acme/rides/daily", current = 2, RELEASED, RELEASED)
        val served = listOf(release(1, "acme/rides/daily", 1), release(2, "acme/rides/daily", 2))
        val post = routeRelease(EndpointMethod.POST, PATH, 1, "acme/rides/daily", 1)
        val early = routeRelease(EndpointMethod.POST, EARLY_PATH, 1, "acme/rides/daily", 2)
        val drafted = routeRelease(EndpointMethod.GET, DRAFTED_PATH, 1, "acme/rides/daily", 1)
        val unpointed = routeRelease(EndpointMethod.GET, UNPOINTED_PATH, 1, "acme/rides/daily", 2)
        receiverTransaction.execute {
            receive(*served.toTypedArray())
            listOf(post, early, drafted, unpointed).forEach { receive(it) }
        }
        val draftedId = endpoints.findByPath(DRAFTED_PATH, EndpointMethod.GET).shouldNotBeNull().id
        jdbc.update(
            "INSERT INTO published_endpoint_versions (endpoint_id, version, status, pipeline_name, pipeline_version, " +
                "timeout_seconds, body_hash, created_by) VALUES (:id, 2, 'DRAFT', 'acme/rides/daily', 1, 30, 'draft-hash', :owner)",
            mapOf("id" to draftedId, "owner" to userId),
        )
        jdbc.update("UPDATE published_endpoints SET current_version = 2 WHERE id = :id", mapOf("id" to draftedId))
        jdbc.update(
            "UPDATE published_endpoints SET current_version = NULL WHERE workspace_id = :ws AND path_pattern = :path",
            mapOf("ws" to workspaceId, "path" to UNPOINTED_PATH),
        )

        val rows = versions.findStoredReleases(workspaceId)

        withClue("one row per route, path bytes then method bytes: $rows") {
            rows.map { it.path to it.method } shouldBe
                listOf(EARLY_PATH to "POST", DRAFTED_PATH to "GET", PATH to "GET", PATH to "POST", UNPOINTED_PATH to "GET")
        }
        withClue("T and its stored hash; the pointer word; the served release only when the pointer names a release") {
            rows.map { listOf(it.newestVersion, it.newestHash, it.pointer, it.currentVersion, it.legacy) } shouldBe
                listOf(
                    listOf(1, early.bodyHash, POINTER_RELEASE, 1, false),
                    listOf(1, drafted.bodyHash, POINTER_OTHER, null, false),
                    listOf(2, served[1].bodyHash, POINTER_RELEASE, 2, false),
                    listOf(1, post.bodyHash, POINTER_RELEASE, 1, false),
                    listOf(1, unpointed.bodyHash, POINTER_NONE, null, false),
                )
        }
        withClue("the planner's numbers: the RELEASED versions ascending, each named by the route key") {
            versions.findReleasedNumbers(workspaceId, EndpointMethod.GET, PATH).map { Triple(it.version, it.bodyHash, it.name) } shouldBe
                served.map { Triple(it.version, it.bodyHash, PATH) }
            versions.findReleasedNumbers(workspaceId, EndpointMethod.GET, DRAFTED_PATH).map { it.version } shouldBe listOf(1)
            versions.findReleasedNumbers(workspaceId, EndpointMethod.POST, EARLY_PATH).single().name shouldBe "POST $EARLY_PATH"
        }
        withClue("a lensed reader's usage: every stored route pins the pipeline through a RELEASED version") {
            endpoints.findReleasedPinning(pipelineId) shouldBe
                rows.map { endpoints.findByPath(it.path, EndpointMethod.valueOf(it.method)).shouldNotBeNull().id }.toSet()
        }
    }

    /**
     * What the receiver's save does with releases the target lacks, in its order: the route created from the HIGHEST
     * release, each release landed at its sent number, then the pointer when the route has none.
     */
    private fun receive(vararg releases: EndpointPromotionImport.Release) {
        val importer = importer()
        val highest = releases.maxBy { it.version }
        val parsed = importer.parse(highest.path)
        if (importer.storedRoute(workspaceId, highest.method, highest.path) == null) {
            importer.createRoute(workspaceId, parsed, highest, userId)
        }
        releases.forEach { importer.land(workspaceId, parsed, it, userId) }
        importer.setPointerIfNone(workspaceId, highest)
    }

    private fun release(
        number: Int,
        pipeline: String,
        pinned: Int,
    ): EndpointPromotionImport.Release {
        val body = EndpointVersionBody(pipeline, pinned, 30, "release $number")
        return EndpointPromotionImport.Release(EndpointMethod.GET, PATH, number, sharedHash(body), body)
    }

    private fun routeRelease(
        method: EndpointMethod,
        path: String,
        number: Int,
        pipeline: String,
        pinned: Int,
    ): EndpointPromotionImport.Release {
        val body = EndpointVersionBody(pipeline, pinned, 30, "$method $path $number")
        return EndpointPromotionImport.Release(method, path, number, sharedHash(body), body)
    }

    private fun storedNumbers(id: UUID): List<Int> =
        jdbc
            .queryForList(
                "SELECT version FROM published_endpoint_versions WHERE endpoint_id = :id ORDER BY version",
                mapOf("id" to id),
                Int::class.java,
            ).map { checkNotNull(it) { "published_endpoint_versions.version is NOT NULL" } }

    // ------------------------------------------------------------------------- helpers

    private fun pins() =
        EndpointPinValidator(
            pipelineRepository = pipelineRepository,
            pipelines = pipelines,
            readOnlyRule = ReadOnlyPipelineRule(PipelineResolver { _, _, _ -> null }, MAX_DEPTH),
            authoring = authoring,
        )

    private fun importer() =
        EndpointPromotionImport(
            endpoints = endpoints,
            versions = versions,
            pipelines = pipelineRepository,
            pins = pins(),
            registry = EndpointRegistry(endpoints),
            timeouts = TIMEOUTS,
        )

    private fun publishing() =
        EndpointPublishService(
            endpoints = endpoints,
            versions = versions,
            pins = pins(),
            registry = EndpointRegistry(endpoints),
            audit = mockk<AuditEventSink>(relaxed = true),
            timeouts = TIMEOUTS,
            authoring = authoring,
        )

    private fun pipeline(
        name: String,
        current: Int?,
        vararg statuses: PipelineVersionStatus,
    ): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO pipelines (id, name, display_name, owner_id, current_version, workspace_id)" +
                " VALUES (:id, :name, 'P', :owner, :current, :ws)",
            mapOf("id" to id, "name" to name, "owner" to userId, "current" to current, "ws" to workspaceId),
        )
        statuses.forEachIndexed { index, status ->
            jdbc.update(
                "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at)" +
                    " VALUES (:id, :version, CAST('{}' AS jsonb), :hash, :status, :owner," +
                    " CASE WHEN :status <> 'DRAFT' THEN CAST(:owner AS UUID) END, CASE WHEN :status <> 'DRAFT' THEN NOW() END)",
                mapOf("id" to id, "version" to index + 1, "hash" to "seed-$index", "status" to status.name, "owner" to userId),
            )
        }
        return id
    }

    private fun readOnlyBody(name: String) =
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
                        id = "rides",
                        description = "",
                        type = NodeType.DQL,
                        source = "pg",
                        template = TemplateRef("test/rides.sql", 1),
                        output = NodeOutput.Caller,
                        dependsOn = emptyList(),
                    ),
                ),
        )

    private fun principal() =
        AuthenticatedPrincipal(
            userId = userId,
            email = "a@b.c",
            displayName = "A",
            authMethod = AuthMethod.OIDC,
            workspaceName = "w",
            workspace = WorkspaceContext(workspaceId, "w"),
        )

    private fun sharedHash(body: EndpointVersionBody): String =
        jdbc
            .queryForObject(
                "SELECT ${PublishedEndpointVersionRepository.API_BODY_HASH_EXPR}",
                PublishedEndpointVersionRepository.bodyParams(body),
                String::class.java,
            ).shouldNotBeNull()

    private fun pointer(id: UUID): Int? =
        jdbc.queryForObject("SELECT current_version FROM published_endpoints WHERE id = :id", mapOf("id" to id), Int::class.javaObjectType)

    private fun count(sql: String): Int = jdbc.queryForObject(sql, mapOf("ws" to workspaceId), Int::class.java).shouldNotBeNull()

    private fun entityCount() = count("SELECT COUNT(*) FROM published_endpoints WHERE workspace_id = :ws")

    private fun versionCount() =
        count(
            "SELECT COUNT(*) FROM published_endpoint_versions v JOIN published_endpoints e ON e.id = v.endpoint_id " +
                "WHERE e.workspace_id = :ws",
        )

    private fun versionLess() =
        count(
            "SELECT COUNT(*) FROM published_endpoints e WHERE e.workspace_id = :ws" +
                " AND NOT EXISTS (SELECT 1 FROM published_endpoint_versions v WHERE v.endpoint_id = e.id)",
        )

    private companion object {
        const val MAX_DEPTH = 5
        const val PATH = "/acme/v1/rides"
        const val EARLY_PATH = "/acme/v1/a"
        const val DRAFTED_PATH = "/acme/v1/ride"
        const val UNPOINTED_PATH = "/acme/v1/z"
        const val POINTER_RELEASE = co.datapipelines.pipeline.release.StoredReleaseRow.POINTER_RELEASE
        const val POINTER_OTHER = co.datapipelines.pipeline.release.StoredReleaseRow.POINTER_OTHER
        const val POINTER_NONE = co.datapipelines.pipeline.release.StoredReleaseRow.POINTER_NONE
        val RELEASED = PipelineVersionStatus.RELEASED
        val TIMEOUTS = EndpointPublishService.TimeoutBounds(defaultSeconds = 30, minSeconds = 1, maxSeconds = 300)
    }
}
