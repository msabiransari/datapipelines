package co.datapipelines.application.promotion

import co.datapipelines.application.SharedPostgres
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.parameters.ParameterErrorCodes
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.visualization.VisualizationErrorCodes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.UUID

/** Real-PostgreSQL integration tests for [JdbcStagedVersionReservation] (#1291). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JdbcStagedVersionReservationIntegrationTest {
    private lateinit var jdbc: NamedParameterJdbcTemplate
    private lateinit var receiveRepo: PromotionReceiveRepository
    private lateinit var stagedRepo: PromotionStagedVersionRepository
    private lateinit var reservation: JdbcStagedVersionReservation

    private val wsA = UUID.fromString("00000000-0000-0000-0000-000000005001")
    private val wsB = UUID.fromString("00000000-0000-0000-0000-000000005002")
    private val opA = UUID.fromString("00000000-0000-0000-0000-000000006001")
    private val opB = UUID.fromString("00000000-0000-0000-0000-000000006002")
    private lateinit var actorId: UUID

    @BeforeAll
    fun connect() {
        jdbc = NamedParameterJdbcTemplate(SharedPostgres.dataSource())
        receiveRepo = PromotionReceiveRepository(jdbc)
        stagedRepo = PromotionStagedVersionRepository(jdbc)
        reservation = JdbcStagedVersionReservation(stagedRepo)
    }

    @BeforeEach
    fun clean() {
        SharedPostgres.ownerJdbc.execute(
            "TRUNCATE promotion_staged_version, promotion_receipt, promotion_receive, promotion_send, workspaces, users CASCADE",
        )
        actorId =
            checkNotNull(
                jdbc.queryForObject(
                    "INSERT INTO users (email, display_name, provider, provider_subject) " +
                        "VALUES (:email, 'Peer', 'google', :sub) RETURNING id",
                    mapOf("email" to "res-${UUID.randomUUID()}@example.com", "sub" to "sub-${UUID.randomUUID()}"),
                    UUID::class.java,
                ),
            )
        seedWorkspaceAndReceipt(wsA, "ws_res_a", opA)
        seedWorkspaceAndReceipt(wsB, "ws_res_b", opB)
    }

    private fun seedWorkspaceAndReceipt(
        ws: UUID,
        name: String,
        opId: UUID,
    ) {
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name, created_by) VALUES (:id, :name, :name, :actor)",
            mapOf("id" to ws, "name" to name, "actor" to actorId),
        )
        receiveRepo.insertReceive(ws, opId, actorId, "peer-key-res", "prod", HASH_A)
        receiveRepo.insertReceipt(ws, opId, 1, FamilyKey.PIPELINE.wire, 1, HASH_A, """{"step":1}""".toByteArray())
    }

    private fun stage(
        ws: UUID,
        family: FamilyKey,
        identity: LogicalObjectKey,
        logicalName: String,
        version: Int = 1,
    ) {
        val opId = if (ws == wsA) opA else opB
        stagedRepo.insertStaged(
            StagedVersionRecord(
                workspaceId = ws,
                family = family,
                canonicalIdentity = identity,
                logicalName = logicalName,
                displayName = logicalName,
                version = version,
                portableBytes = """{"name":"$logicalName"}""".toByteArray(),
                bodyHash = HASH_A,
                formatVersion = 1,
                pinsJson = "[]",
                localRequirementsJson = "[]",
                impactFactsJson = "{}",
                sourceOperationId = opId,
                sourceStepId = 1,
                stagedAt = Instant.EPOCH,
            ),
        )
    }

    @Test
    fun `A4a requireVersionNotStaged allows absent or other versions and refuses staged versions per family`() {
        val cases =
            listOf(
                FamilyKey.TEMPLATE to PipelineErrorCodes.Template.VERSION_CONFLICT,
                FamilyKey.PARAMETER_SET to ParameterErrorCodes.VERSION_CONFLICT,
                FamilyKey.PIPELINE to PipelineErrorCodes.Versioning.VERSION_CONFLICT,
                FamilyKey.VISUALIZATION to VisualizationErrorCodes.VERSION_CONFLICT,
                FamilyKey.DASHBOARD to DashboardErrorCodes.VERSION_CONFLICT,
                FamilyKey.API_ENDPOINT to PipelineErrorCodes.Endpoint.VERSION_CONFLICT,
                FamilyKey("composite_rule") to "composite_rule.version.conflict",
            )
        reservation.requireVersionNotStaged(wsA, FamilyKey.PIPELINE.wire, listOf("none"), 1, "save")

        for ((family, expectedCode) in cases) {
            val comps = listOf("obj-${family.wire}")
            stage(wsA, family, LogicalObjectKey(comps), "name-${family.wire}", version = 2)

            reservation.requireVersionNotStaged(wsA, family.wire, comps, 1, "save")

            val err =
                shouldThrow<DatapipelinesException> {
                    reservation.requireVersionNotStaged(wsA, family.wire, comps, 2, "save")
                }
            err.code shouldBe expectedCode
            err.details shouldBe
                mapOf(
                    "reason" to "staged_version_reserved",
                    "family" to family.wire,
                    "version" to 2,
                    "action" to "save",
                )
        }
    }

    @Test
    fun `A4b requireNameNotStaged checks null, matching and differing expected identities`() {
        val holder = listOf("part1", "part2")
        stage(wsA, FamilyKey.PIPELINE, LogicalObjectKey(holder), "orders/daily", version = 1)

        val errNull =
            shouldThrow<DatapipelinesException> {
                reservation.requireNameNotStaged(wsA, FamilyKey.PIPELINE.wire, "orders/daily", null)
            }
        errNull.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_NAME_HELD
        errNull.details["reason"] shouldBe "staged_name_reserved"
        errNull.details["held_by"] shouldBe "part1:part2"

        reservation.requireNameNotStaged(wsA, FamilyKey.PIPELINE.wire, "orders/daily", holder)

        val errOther =
            shouldThrow<DatapipelinesException> {
                reservation.requireNameNotStaged(wsA, FamilyKey.PIPELINE.wire, "orders/daily", listOf("other-id"))
            }
        errOther.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_NAME_HELD
        errOther.details["reason"] shouldBe "staged_name_reserved"
        errOther.details["held_by"] shouldBe "part1:part2"

        reservation.requireNameNotStaged(wsA, FamilyKey.PIPELINE.wire, "orders/unclaimed", null)
    }

    @Test
    fun `A4c requireIdentityNotStaged refuses any staged version in same workspace and allows other workspace`() {
        val comps = listOf("entity-1")
        stage(wsA, FamilyKey.DASHBOARD, LogicalObjectKey(comps), "dash/one", version = 3)

        val err =
            shouldThrow<DatapipelinesException> {
                reservation.requireIdentityNotStaged(wsA, FamilyKey.DASHBOARD.wire, comps, "create")
            }
        err.code shouldBe DashboardErrorCodes.VERSION_CONFLICT
        err.details shouldBe
            mapOf(
                "reason" to "staged_identity_reserved",
                "family" to FamilyKey.DASHBOARD.wire,
                "action" to "create",
            )

        reservation.requireIdentityNotStaged(wsB, FamilyKey.DASHBOARD.wire, comps, "create")
    }

    @Test
    fun `A4d-i requireRouteNotStagedConflict ignores unparsable path and unknown method`() {
        stage(wsA, FamilyKey.API_ENDPOINT, LogicalObjectKey(listOf("/acme/v1/orders", "GET")), "/acme/v1/orders", 1)

        reservation.requireRouteNotStagedConflict(wsA, "not-a-valid-path", "GET", allowExactSameRoute = false)
        reservation.requireRouteNotStagedConflict(wsA, "/acme/v1/orders", "PATCH", allowExactSameRoute = false)
    }

    @Test
    fun `A4d-ii same workspace exact staged route respects allowExactSameRoute`() {
        stage(wsA, FamilyKey.API_ENDPOINT, LogicalObjectKey(listOf("/acme/v1/orders", "GET")), "/acme/v1/orders", 1)

        val err =
            shouldThrow<DatapipelinesException> {
                reservation.requireRouteNotStagedConflict(wsA, "/acme/v1/orders", "GET", allowExactSameRoute = false)
            }
        err.code shouldBe PipelineErrorCodes.Endpoint.PATH_CONFLICT
        err.details shouldBe
            mapOf(
                "reason" to "staged_route_reserved",
                "path" to "/acme/v1/orders",
                "method" to "GET",
            )

        reservation.requireRouteNotStagedConflict(wsA, "/acme/v1/orders", "GET", allowExactSameRoute = true)
    }

    @Test
    fun `A4d-iii same workspace overlapping staged route names conflicting path`() {
        stage(wsA, FamilyKey.API_ENDPOINT, LogicalObjectKey(listOf("/acme/v1/orders/{id}", "GET")), "/acme/v1/orders/{id}", 1)

        val err =
            shouldThrow<DatapipelinesException> {
                reservation.requireRouteNotStagedConflict(wsA, "/acme/v1/orders/latest", "GET", allowExactSameRoute = true)
            }
        err.code shouldBe PipelineErrorCodes.Endpoint.PATH_CONFLICT
        err.details shouldBe
            mapOf(
                "reason" to "staged_route_overlap",
                "path" to "/acme/v1/orders/latest",
                "conflicting_path" to "/acme/v1/orders/{id}",
                "method" to "GET",
            )
    }

    @Test
    fun `A4d-iv another workspace overlapping staged route redacts path and reason`() {
        val foreignPattern = "/acme/v1/secret/{order_id}"
        stage(wsB, FamilyKey.API_ENDPOINT, LogicalObjectKey(listOf(foreignPattern, "GET")), foreignPattern, 1)

        val err =
            shouldThrow<DatapipelinesException> {
                reservation.requireRouteNotStagedConflict(wsA, "/acme/v1/secret/items", "GET", allowExactSameRoute = false)
            }
        err.code shouldBe PipelineErrorCodes.Endpoint.PATH_CONFLICT
        err.details.keys shouldBe setOf("path", "method")
        err.details["path"] shouldBe "/acme/v1/secret/items"
        err.details["method"] shouldBe "GET"
        err.message shouldNotContain foreignPattern
        err.details.values.joinToString() shouldNotContain foreignPattern
    }

    @Test
    fun `A4d-v different method, single-component identity, and unparsable staged path are ignored`() {
        stage(wsA, FamilyKey.API_ENDPOINT, LogicalObjectKey(listOf("/acme/v1/items", "POST")), "/acme/v1/items", 1)
        stage(wsA, FamilyKey.API_ENDPOINT, LogicalObjectKey(listOf("single-component")), "/acme/v1/items", 1)
        stage(wsA, FamilyKey.API_ENDPOINT, LogicalObjectKey(listOf("bad path !!", "GET")), "bad", 1)

        reservation.requireRouteNotStagedConflict(wsA, "/acme/v1/items", "GET", allowExactSameRoute = false)
    }

    private companion object {
        val HASH_A = "a".repeat(64)
    }
}
