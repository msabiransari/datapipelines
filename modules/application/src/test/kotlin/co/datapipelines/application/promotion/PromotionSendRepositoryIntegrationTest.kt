package co.datapipelines.application.promotion

import co.datapipelines.application.SharedPostgres
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/** Real-PostgreSQL integration tests for [PromotionSendRepository] (#1291). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PromotionSendRepositoryIntegrationTest {
    private val mapper = ObjectMapper()
    private lateinit var jdbc: NamedParameterJdbcTemplate
    private lateinit var repo: PromotionSendRepository

    private val wsA = UUID.fromString("00000000-0000-0000-0000-000000004001")
    private val wsB = UUID.fromString("00000000-0000-0000-0000-000000004002")
    private lateinit var actorA: UUID
    private lateinit var actorB: UUID

    @BeforeAll
    fun connect() {
        jdbc = NamedParameterJdbcTemplate(SharedPostgres.dataSource())
        repo = PromotionSendRepository(jdbc)
    }

    @BeforeEach
    fun clean() {
        SharedPostgres.ownerJdbc.execute(
            "TRUNCATE promotion_staged_version, promotion_receipt, promotion_receive, promotion_send, workspaces, users CASCADE",
        )
        actorA = insertUser("send-a")
        actorB = insertUser("send-b")
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name, created_by) VALUES (:id, 'ws_send_a', 'A', :actor)",
            mapOf("id" to wsA, "actor" to actorA),
        )
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name, created_by) VALUES (:id, 'ws_send_b', 'B', :actor)",
            mapOf("id" to wsB, "actor" to actorA),
        )
    }

    private fun insertUser(prefix: String): UUID =
        checkNotNull(
            jdbc.queryForObject(
                "INSERT INTO users (email, display_name, provider, provider_subject) " +
                    "VALUES (:email, :name, 'google', :sub) RETURNING id",
                mapOf("email" to "$prefix-${UUID.randomUUID()}@example.com", "name" to prefix, "sub" to "sub-${UUID.randomUUID()}"),
                UUID::class.java,
            ),
        )

    private fun record(
        ws: UUID = wsA,
        opId: UUID = UUID.randomUUID(),
        subId: UUID = UUID.randomUUID(),
        actor: UUID = actorA,
        target: String = "prod-east",
        status: String = PromotionSendRecord.STATUS_RUNNING,
        nextStep: Int = 1,
        pendingStep: Int? = 1,
        pendingIntent: String? = PromotionSendRecord.INTENT_SEND,
        revision: Long = 1L,
    ): PromotionSendRecord =
        PromotionSendRecord(
            workspaceId = ws,
            operationId = opId,
            submissionId = subId,
            actorId = actor,
            targetIdentity = target,
            selectedRootsJson = """{"pipelines":["orders"]}""",
            planSha256 = HASH_A,
            stepPushesJson = """[{"step":1,"family":"pipeline"}]""",
            receiptsJson = """{"1":{"status":"pending"}}""",
            planSummaryJson = """{"steps":2}""",
            nextStep = nextStep,
            pendingStep = pendingStep,
            pendingIntent = pendingIntent,
            status = status,
            revision = revision,
            updatedAt = Instant.EPOCH,
        )

    @Test
    fun `A3a insertInitial round-trips through findByOperation and findBySubmission with DB updatedAt`() {
        val inserted = record()
        repo.insertInitial(inserted)

        val byOp = repo.findByOperation(wsA, inserted.operationId).shouldNotBeNull()
        val bySub = repo.findBySubmission(wsA, inserted.submissionId).shouldNotBeNull()
        bySub shouldBe byOp
        byOp.workspaceId shouldBe inserted.workspaceId
        byOp.operationId shouldBe inserted.operationId
        byOp.submissionId shouldBe inserted.submissionId
        byOp.actorId shouldBe inserted.actorId
        byOp.targetIdentity shouldBe inserted.targetIdentity
        mapper.readTree(byOp.selectedRootsJson) shouldBe mapper.readTree(inserted.selectedRootsJson)
        byOp.planSha256 shouldBe inserted.planSha256
        mapper.readTree(byOp.stepPushesJson) shouldBe mapper.readTree(inserted.stepPushesJson)
        mapper.readTree(byOp.receiptsJson) shouldBe mapper.readTree(inserted.receiptsJson)
        mapper.readTree(byOp.planSummaryJson) shouldBe mapper.readTree(inserted.planSummaryJson)
        byOp.nextStep shouldBe inserted.nextStep
        byOp.pendingStep shouldBe inserted.pendingStep
        byOp.pendingIntent shouldBe inserted.pendingIntent
        byOp.status shouldBe inserted.status
        byOp.revision shouldBe inserted.revision
        byOp.updatedAt shouldBeGreaterThan Instant.parse("2020-01-01T00:00:00Z")

        repo.findByOperation(wsB, inserted.operationId).shouldBeNull()
        repo.findBySubmission(wsB, inserted.submissionId).shouldBeNull()
    }

    @Test
    fun `A3b duplicate submission id in same workspace fails and leaves one row`() {
        val subId = UUID.randomUUID()
        val first = record(subId = subId)
        val second = record(subId = subId)
        repo.insertInitial(first)

        shouldThrow<DataIntegrityViolationException> { repo.insertInitial(second) }

        val count =
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM public.promotion_send WHERE workspace_id = :ws AND submission_id = :sub",
                mapOf("ws" to wsA, "sub" to subId),
                Int::class.java,
            )
        count shouldBe 1
        repo.findBySubmission(wsA, subId).shouldNotBeNull().operationId shouldBe first.operationId
    }

    @Test
    fun `A3c findIncompleteForActor filters by status, actor, target, workspace and limits to 20 newest`() {
        val baseTime = Instant.parse("2026-12-01T12:00:00Z")
        val running = record(status = PromotionSendRecord.STATUS_RUNNING)
        val paused = record(status = PromotionSendRecord.STATUS_PAUSED, pendingStep = null, pendingIntent = null)
        val unknown =
            record(
                status = PromotionSendRecord.STATUS_UNKNOWN,
                pendingStep = 1,
                pendingIntent = PromotionSendRecord.INTENT_SETTLE,
            )
        val stopped = record(status = PromotionSendRecord.STATUS_STOPPED, pendingStep = null, pendingIntent = null)
        val complete = record(status = PromotionSendRecord.STATUS_COMPLETE, pendingStep = null, pendingIntent = null)
        val otherActor = record(actor = actorB, status = PromotionSendRecord.STATUS_RUNNING)
        val otherTarget = record(target = "prod-west", status = PromotionSendRecord.STATUS_RUNNING)
        val otherWs = record(ws = wsB, status = PromotionSendRecord.STATUS_RUNNING)

        listOf(running, paused, unknown, stopped, complete, otherActor, otherTarget, otherWs).forEach(repo::insertInitial)
        setUpdatedAt(wsA, running.operationId, baseTime.plusSeconds(10))
        setUpdatedAt(wsA, paused.operationId, baseTime.plusSeconds(30))
        setUpdatedAt(wsA, unknown.operationId, baseTime.plusSeconds(20))

        repo.findIncompleteForActor(wsA, actorA, "prod-east").map { it.operationId } shouldContainExactly
            listOf(paused.operationId, unknown.operationId, running.operationId)

        val extra =
            (1..18).map { idx ->
                val rec = record(status = PromotionSendRecord.STATUS_RUNNING)
                repo.insertInitial(rec)
                setUpdatedAt(wsA, rec.operationId, baseTime.plusSeconds(100L + idx))
                rec.operationId
            }
        val capped = repo.findIncompleteForActor(wsA, actorA, "prod-east")
        capped.size shouldBe 20
        capped.map { it.operationId } shouldContainExactly (extra.reversed() + listOf(paused.operationId, unknown.operationId))
    }

    @Test
    fun `A3d updateProgress advances revision and updates stepPushesJson only when provided`() {
        val rec = record(revision = 1L)
        repo.insertInitial(rec)

        val updatedNullPushes =
            repo.updateProgress(
                workspaceId = wsA,
                operationId = rec.operationId,
                expectedRevision = 1L,
                nextStep = 2,
                pendingStep = 2,
                pendingIntent = PromotionSendRecord.INTENT_SETTLE,
                status = PromotionSendRecord.STATUS_UNKNOWN,
                receiptsJson = """{"1":{"status":"accepted"}}""",
                stepPushesJson = null,
            )
        updatedNullPushes.shouldBeTrue()
        val afterFirst = repo.findByOperation(wsA, rec.operationId).shouldNotBeNull()
        afterFirst.nextStep shouldBe 2
        afterFirst.pendingStep shouldBe 2
        afterFirst.pendingIntent shouldBe PromotionSendRecord.INTENT_SETTLE
        afterFirst.status shouldBe PromotionSendRecord.STATUS_UNKNOWN
        afterFirst.revision shouldBe 2L
        mapper.readTree(afterFirst.receiptsJson) shouldBe mapper.readTree("""{"1":{"status":"accepted"}}""")
        mapper.readTree(afterFirst.stepPushesJson) shouldBe mapper.readTree(rec.stepPushesJson)

        val newPushes = """[{"step":1,"family":"pipeline"},{"step":2,"family":"dashboard"}]"""
        val updatedWithPushes =
            repo.updateProgress(
                workspaceId = wsA,
                operationId = rec.operationId,
                expectedRevision = 2L,
                nextStep = 3,
                pendingStep = null,
                pendingIntent = null,
                status = PromotionSendRecord.STATUS_COMPLETE,
                receiptsJson = """{"1":{"status":"accepted"},"2":{"status":"accepted"}}""",
                stepPushesJson = newPushes,
            )
        updatedWithPushes.shouldBeTrue()
        val afterSecond = repo.findByOperation(wsA, rec.operationId).shouldNotBeNull()
        afterSecond.nextStep shouldBe 3
        afterSecond.pendingStep.shouldBeNull()
        afterSecond.pendingIntent.shouldBeNull()
        afterSecond.status shouldBe PromotionSendRecord.STATUS_COMPLETE
        afterSecond.revision shouldBe 3L
        mapper.readTree(afterSecond.stepPushesJson) shouldBe mapper.readTree(newPushes)
    }

    @Test
    fun `A3e updateProgress with stale revision returns false and leaves row unchanged`() {
        val rec = record(revision = 2L)
        repo.insertInitial(rec)
        val before = repo.findByOperation(wsA, rec.operationId).shouldNotBeNull()

        val applied =
            repo.updateProgress(
                workspaceId = wsA,
                operationId = rec.operationId,
                expectedRevision = 1L,
                nextStep = 9,
                pendingStep = null,
                pendingIntent = null,
                status = PromotionSendRecord.STATUS_COMPLETE,
                receiptsJson = """{"9":{"status":"accepted"}}""",
                stepPushesJson = """[{"step":9}]""",
            )
        applied.shouldBeFalse()

        val after = repo.findByOperation(wsA, rec.operationId).shouldNotBeNull()
        after shouldBe before
    }

    private fun setUpdatedAt(
        ws: UUID,
        opId: UUID,
        at: Instant,
    ) {
        SharedPostgres.ownerJdbc.update(
            "UPDATE public.promotion_send SET updated_at = ? WHERE workspace_id = ? AND operation_id = ?",
            Timestamp.from(at),
            ws,
            opId,
        )
    }

    private companion object {
        val HASH_A = "a".repeat(64)
    }
}
