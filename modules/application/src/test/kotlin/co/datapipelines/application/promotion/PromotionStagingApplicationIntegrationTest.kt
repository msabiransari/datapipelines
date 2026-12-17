package co.datapipelines.application.promotion

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.dependencies.EndpointVersionPipelineConsumers
import co.datapipelines.application.dependencies.IncomingRows
import co.datapipelines.application.dependencies.PostgresStatementCeiling
import co.datapipelines.application.dependencies.StatementBudgetExhausted
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointPath
import co.datapipelines.application.endpoints.EndpointPinValidator
import co.datapipelines.application.endpoints.EndpointPromotionImport
import co.datapipelines.application.endpoints.EndpointPublishService
import co.datapipelines.application.endpoints.EndpointRegistry
import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.application.endpoints.LegacyEndpointColumns
import co.datapipelines.application.endpoints.PublishedEndpoint
import co.datapipelines.application.endpoints.PublishedEndpointRepository
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.application.endpoints.ReadOnlyPipelineRule
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.EndpointVersionPin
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
import co.datapipelines.pipeline.ResolvedPipeline
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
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
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/** Real-PostgreSQL integration tests for staged API consumers, staging endpoint validation, and StatementCeiling.reapply (#1291 A6). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PromotionStagingApplicationIntegrationTest {
    private lateinit var dataSource: DataSource
    private lateinit var jdbc: NamedParameterJdbcTemplate
    private lateinit var transactions: TransactionTemplate
    private lateinit var endpoints: PublishedEndpointRepository
    private lateinit var versions: PublishedEndpointVersionRepository
    private lateinit var pipelinesRepo: PipelineRepository
    private lateinit var receiveRepo: PromotionReceiveRepository
    private lateinit var stagedRepo: PromotionStagedVersionRepository
    private val pipelineService = mockk<PipelineService>()

    private val wsA = UUID.fromString("00000000-0000-0000-0000-000000009001")
    private val wsB = UUID.fromString("00000000-0000-0000-0000-000000009002")
    private val opA = UUID.fromString("00000000-0000-0000-0000-000000009101")
    private lateinit var actorId: UUID

    @BeforeAll
    fun connect() {
        dataSource = SharedPostgres.dataSource()
        jdbc = NamedParameterJdbcTemplate(dataSource)
        transactions = TransactionTemplate(DataSourceTransactionManager(dataSource))
        endpoints = PublishedEndpointRepository(jdbc)
        versions = PublishedEndpointVersionRepository(jdbc)
        pipelinesRepo = PipelineRepository(jdbc)
        receiveRepo = PromotionReceiveRepository(jdbc)
        stagedRepo = PromotionStagedVersionRepository(jdbc)
    }

    @BeforeEach
    fun clean() {
        SharedPostgres.ownerJdbc.execute(
            "TRUNCATE promotion_staged_version, promotion_receipt, promotion_receive, promotion_send, " +
                "published_endpoint_versions, published_endpoints, pipeline_versions, pipelines, workspaces, users CASCADE",
        )
        actorId =
            checkNotNull(
                jdbc.queryForObject(
                    "INSERT INTO users (email, display_name, provider, provider_subject) " +
                        "VALUES (:email, 'Actor', 'google', :sub) RETURNING id",
                    mapOf("email" to "stg-${UUID.randomUUID()}@example.com", "sub" to "sub-${UUID.randomUUID()}"),
                    UUID::class.java,
                ),
            )
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name, created_by) VALUES (:id, 'ws_stg_a', 'A', :actor)",
            mapOf("id" to wsA, "actor" to actorId),
        )
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name, created_by) VALUES (:id, 'ws_stg_b', 'B', :actor)",
            mapOf("id" to wsB, "actor" to actorId),
        )
        receiveRepo.insertReceive(wsA, opA, actorId, "peer-key-stg", "prod", HASH_A)
        receiveRepo.insertReceipt(wsA, opA, 1, FamilyKey.API_ENDPOINT.wire, 1, HASH_A, """{"step":1}""".toByteArray())
    }

    @Test
    fun `A6 ApiAndScheduleConsumers includes staged api_endpoint pins for matching pipeline and version`() {
        stagedRepo.insertStaged(
            StagedVersionRecord(
                workspaceId = wsA,
                family = FamilyKey.API_ENDPOINT,
                canonicalIdentity = LogicalObjectKey.of("/v1/orders", "GET"),
                logicalName = "/v1/orders",
                displayName = "/v1/orders",
                version = 2,
                portableBytes = """{"pipeline":"orders","pipeline_version":3}""".toByteArray(),
                bodyHash = HASH_A,
                formatVersion = 1,
                pinsJson = "[]",
                localRequirementsJson = "[]",
                impactFactsJson = "{}",
                sourceOperationId = opA,
                sourceStepId = 1,
                stagedAt = Instant.EPOCH,
            ),
        )
        val noLiveRows = IncomingRows { _, _, _, _, _ -> emptyList() }
        val consumers = EndpointVersionPipelineConsumers(noLiveRows, stagedRepo)

        val expected = EndpointVersionPin(path = "/v1/orders", version = 2, status = PipelineVersionStatus.RELEASED, pipelineVersion = 3)
        consumers.liveVersionPins(wsA, "orders", 3) shouldContainExactly listOf(expected)
        consumers.anyVersionPins(wsA, "orders") shouldContainExactly listOf(expected)
        consumers.liveVersionPins(wsA, "orders", 2).shouldBeEmpty()
        consumers.anyVersionPins(wsA, "other_pipe").shouldBeEmpty()
    }

    @Test
    fun `A6 EndpointPinValidator checkForStaging admits staged-only pipeline and refuses without resolver`() {
        val stagedPipeline = readOnlyPipeline("staged_orders")
        val stagedResolver =
            PipelineResolver { ws, name, version ->
                if (ws == wsA && name == "staged_orders" && version == 2) {
                    ResolvedPipeline(stagedPipeline, entityDiscarded = false)
                } else {
                    null
                }
            }
        val validator =
            EndpointPinValidator(
                pipelineRepository = pipelinesRepo,
                pipelines = pipelineService,
                readOnlyRule = ReadOnlyPipelineRule(PipelineResolver { _, _, _ -> null }, 5),
                authoring = AuthoringGuard(false),
            )
        val parsed = EndpointPath.parse("/acme/v1/staged-orders").getOrThrow()
        val body = EndpointVersionBody("staged_orders", 2, 30, "staged route")

        validator.checkForStaging(wsA, parsed, body, EndpointMethod.GET, stagedResolver)

        val missingErr =
            shouldThrow<DatapipelinesException> {
                validator.checkForStaging(wsA, parsed, body, EndpointMethod.GET, null)
            }
        missingErr.code shouldBe PipelineErrorCodes.Execution.NOT_FOUND

        val liveId = seedReleasedPipeline(wsA, "live_orders", 1)
        every { pipelineService.findExecutable(wsA, any(), match { it.id == liveId }, 1) } returns
            PipelineService.ExecutablePipeline(
                checkNotNull(pipelinesRepo.findByName(wsA, "live_orders")),
                1,
                "{}",
                readOnlyPipeline("live_orders"),
            )
        validator.checkForStaging(wsA, parsed, EndpointVersionBody("live_orders", 1, 30, "live"), EndpointMethod.GET, null)
    }

    @Test
    fun `A6 EndpointPromotionImport validateForStaging and checkPathConflictForStaging guard routes without writes`() {
        val pipeA = seedReleasedPipeline(wsA, "orders_a", 1)
        val pipeB = seedReleasedPipeline(wsB, "orders_b", 1)
        transactions.execute {
            seedEndpoint(wsA, "/acme/v1/orders/list", pipeA)
            seedEndpoint(wsB, "/acme/v1/foreign/{code}", pipeB)
        }
        val beforeCount = jdbc.queryForObject("SELECT COUNT(*) FROM published_endpoints", emptyMap<String, Any>(), Int::class.java)
        val stagedResolver = PipelineResolver { _, name, _ -> ResolvedPipeline(readOnlyPipeline(name), entityDiscarded = false) }
        val importer = stagingImporter()
        val body = EndpointVersionBody("staged_only", 1, 30, "desc")

        transactions.execute {
            importer.validateForStaging(
                wsA,
                EndpointPath.parse("/acme/v1/orders/list").getOrThrow(),
                EndpointPromotionImport.Release(EndpointMethod.GET, "/acme/v1/orders/list", 2, HASH_A, body),
                stagedResolver,
            )
        }

        val sameWsConflict =
            shouldThrow<DatapipelinesException> {
                transactions.execute {
                    importer.validateForStaging(
                        wsA,
                        EndpointPath.parse("/acme/v1/orders/{item_id}").getOrThrow(),
                        EndpointPromotionImport.Release(EndpointMethod.GET, "/acme/v1/orders/{item_id}", 1, HASH_A, body),
                        stagedResolver,
                    )
                }
            }
        sameWsConflict.code shouldBe PipelineErrorCodes.Endpoint.PATH_CONFLICT
        sameWsConflict.details["conflicting_path"] shouldBe "/acme/v1/orders/list"

        val foreignPath = EndpointPath.parse("/acme/v1/foreign/items").getOrThrow()
        val foreignConflict =
            shouldThrow<DatapipelinesException> {
                transactions.execute { endpoints.checkPathConflictForStaging(wsA, foreignPath, EndpointMethod.GET) }
            }
        foreignConflict.code shouldBe PipelineErrorCodes.Endpoint.PATH_CONFLICT
        foreignConflict.message shouldNotContain "/acme/v1/foreign/{code}"
        foreignConflict.details.values.joinToString() shouldNotContain "/acme/v1/foreign/{code}"

        jdbc.queryForObject("SELECT COUNT(*) FROM published_endpoints", emptyMap<String, Any>(), Int::class.java) shouldBe beforeCount
    }

    private fun seedEndpoint(
        ws: UUID,
        pathPattern: String,
        pipelineId: UUID,
    ) {
        val now = Instant.now()
        val parsed = EndpointPath.parse(pathPattern).getOrThrow()
        endpoints.insert(
            PublishedEndpoint(
                id = UUID.randomUUID(),
                workspaceId = ws,
                pathPattern = parsed.pattern,
                method = EndpointMethod.GET,
                isEnabled = true,
                createdBy = actorId,
                createdAt = now,
                updatedAt = now,
                parsed = parsed,
            ),
            LegacyEndpointColumns(pipelineId, 30, "seeded"),
        )
    }

    private fun stagingImporter(): EndpointPromotionImport {
        val validator =
            EndpointPinValidator(
                pipelineRepository = pipelinesRepo,
                pipelines = pipelineService,
                readOnlyRule = ReadOnlyPipelineRule(PipelineResolver { _, _, _ -> null }, 5),
                authoring = AuthoringGuard(false),
            )
        return EndpointPromotionImport(
            endpoints = endpoints,
            versions = versions,
            pipelines = pipelinesRepo,
            pins = validator,
            registry = EndpointRegistry(endpoints),
            timeouts = EndpointPublishService.TimeoutBounds(30, 1, 300),
            stagedReservation = JdbcStagedVersionReservation(stagedRepo),
        )
    }

    @Test
    fun `A6 StatementCeiling reapply updates transaction timeout, rejects spent budget, and no-ops outside within`() {
        val ceiling = PostgresStatementCeiling(dataSource)
        StatementCeiling.NONE.reapply()
        ceiling.reapply()

        var remaining = Duration.ofMillis(4321)
        val observedTimeout =
            transactions.execute {
                ceiling.within({ remaining }) {
                    remaining = Duration.ofMillis(2150)
                    ceiling.reapply()
                    jdbc.jdbcTemplate.queryForObject("SHOW statement_timeout", String::class.java)
                }
            }
        observedTimeout shouldBe "${PostgresStatementCeiling.millis(Duration.ofMillis(2150))}ms"

        shouldThrow<StatementBudgetExhausted> {
            transactions.execute {
                var budget = Duration.ofMillis(500)
                ceiling.within({ budget }) {
                    budget = Duration.ZERO
                    ceiling.reapply()
                }
            }
        }
    }

    private fun seedReleasedPipeline(
        ws: UUID,
        name: String,
        version: Int,
    ): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO pipelines (id, name, display_name, owner_id, current_version, workspace_id) " +
                "VALUES (:id, :name, :name, :actor, :ver, :ws)",
            mapOf("id" to id, "name" to name, "actor" to actorId, "ver" to version, "ws" to ws),
        )
        jdbc.update(
            "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at) " +
                "VALUES (:id, :ver, CAST('{}' AS jsonb), :hash, 'RELEASED', :actor, :actor, NOW())",
            mapOf("id" to id, "ver" to version, "hash" to HASH_A, "actor" to actorId),
        )
        return id
    }

    private fun readOnlyPipeline(name: String): Pipeline =
        Pipeline(
            schemaVersion = Pipeline.SUPPORTED_SCHEMA_VERSION,
            name = name,
            displayName = name,
            description = "",
            settings = PipelineSettings(),
            parameters = emptyMap(),
            nodes =
                listOf(
                    Node(
                        id = "read",
                        description = "",
                        type = NodeType.DQL,
                        source = "pg",
                        template = TemplateRef("acme/read.sql", 1),
                        output = NodeOutput.Caller,
                        dependsOn = emptyList(),
                    ),
                ),
        )

    private companion object {
        val HASH_A = "a".repeat(64)
    }
}
