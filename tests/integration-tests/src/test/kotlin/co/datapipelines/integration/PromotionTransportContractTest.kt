package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.web.pipelines.PromotionIdentities
import co.datapipelines.web.pipelines.PromotionRun
import co.datapipelines.web.pipelines.PromotionService
import co.datapipelines.web.pipelines.PromotionTargetClient
import co.datapipelines.web.pipelines.PromotionWire
import co.datapipelines.web.ui.PromotionResultView
import co.datapipelines.web.ui.PromotionRunFlash
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.sql.DriverManager
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * #1291 P01b — Transport durability, receipt replay, human retry, settlement and staging isolation contract test.
 *
 * Piece 2 starts with the first failing case (`prompts/1291-promotion-transport.md:132`): drop the HTTP reply after
 * the real target transaction commits, restart the sender against the same metadata database, and require the human's
 * retry to recover the original receipt (`object_created = true`, `added`, original counts and warnings) with a single
 * stored effect and a single `auth.promotion.accepted` audit row.
 */
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@Suppress("LargeClass") // one transport contract over one pair of booted servers; a split re-boots both per part
class PromotionTransportContractTest {
    private val mapper = ObjectMapper()

    @Test
    @Order(1)
    fun `dropped reply after real target commit recovers receipt on sender restart and retry with single effect`() {
        registerDatasourceOn(portDev, DATASOURCE)
        registerDatasourceOn(portUat, DATASOURCE)
        createAndReleaseTemplateOn(portDev, TEMPLATE_ID, "SELECT 1 AS n")
        createAndReleasePipelineOn(portDev, PIPELINE_NAME, TEMPLATE_ID)

        // Drop the reply of the 2nd push (the pipeline step) AFTER uat commits its real PostgreSQL transaction.
        relay.dropReplyOnPushNumber.set(2)

        val devWsId = UUID.fromString(devJdbc.scalar("SELECT id::text FROM workspaces WHERE name = '$WORKSPACE'"))
        val firstRun =
            devPromotionService().promoteSelection(
                workspaceId = devWsId,
                workspaceName = WORKSPACE,
                actor = ADMIN_USER_ID,
                lensed = false,
                selection = mapOf(FamilyKey.PIPELINE to listOf(PIPELINE_NAME)),
            )

        // Step 1 (template) succeeded; step 2 (pipeline) committed on uat, then its HTTP reply was dropped.
        firstRun.state shouldBe PromotionRun.STATE_UNKNOWN
        firstRun.applied.size shouldBe 1
        val stopped = checkNotNull(firstRun.stopped)
        stopped.step.family shouldBe FamilyKey.PIPELINE
        withClue("uat really committed the pipeline before the relay dropped the HTTP reply") {
            uatJdbc.scalar("SELECT COUNT(*) FROM pipelines WHERE name = '$PIPELINE_NAME'").toInt() shouldBe 1
            uatJdbc.scalar("SELECT COUNT(*) FROM pipeline_versions").toInt() shouldBe 1
        }
        val acceptedAuditsBeforeRetry =
            uatJdbc.scalar("SELECT COUNT(*) FROM audit_log WHERE event = 'auth.promotion.accepted'").toInt()
        acceptedAuditsBeforeRetry shouldBe 2

        // Restart the sender against the SAME Postgres and Redis, then clear the fault and have the human resume.
        relay.dropReplyOnPushNumber.set(0)
        restartDev()

        val incomplete = devPromotionService().incompleteOperations(devWsId, ADMIN_USER_ID)
        incomplete.size shouldBe 1
        incomplete.single().operationId shouldBe firstRun.runId

        val resumedRun =
            devPromotionService().resumeOperation(
                workspaceId = devWsId,
                workspaceName = WORKSPACE,
                actor = ADMIN_USER_ID,
                operationId = UUID.fromString(firstRun.runId),
            )

        resumedRun.state shouldBe PromotionRun.STATE_COMPLETED
        resumedRun.applied.size shouldBe 2
        val pipelineStep = resumedRun.applied.last()
        val pipelineObj = pipelineStep.receipt.objects.single()
        pipelineObj.objectCreated shouldBe true
        pipelineObj.outcomes.single().result shouldBe PromotionWire.RESULT_ADDED
        pipelineObj.outcomes.single().visibility shouldBe PromotionWire.VISIBILITY_ELIGIBLE
        pipelineStep.receipt.counts.added shouldBe 1
        pipelineStep.receipt.counts.unchanged shouldBe 0
        devPromotionService().incompleteOperations(devWsId, ADMIN_USER_ID) shouldBe emptyList()

        // Single stored effect and single accepted audit per step on uat, and step_pushes_json compacted on complete.
        uatJdbc.scalar("SELECT COUNT(*) FROM pipelines WHERE name = '$PIPELINE_NAME'").toInt() shouldBe 1
        uatJdbc.scalar("SELECT COUNT(*) FROM pipeline_versions").toInt() shouldBe 1
        uatJdbc.scalar("SELECT COUNT(*) FROM audit_log WHERE event = 'auth.promotion.accepted'").toInt() shouldBe 2
        devJdbc.scalar("SELECT step_pushes_json::text FROM promotion_send WHERE operation_id = '${firstRun.runId}'") shouldBe "[]"
    }

    @Test
    @Order(2)
    fun `identical concurrent pushes under same operation_id and step_id commit once, audit once, and return byte-identical receipts`() {
        val tplId = "test/tx_concurrent.sql"
        val step = templatePushStep(tplId, "SELECT 42 AS n")
        val auditBefore = uatAcceptedCount()

        val start = CountDownLatch(1)
        val futures =
            (1..2).map {
                CompletableFuture.supplyAsync {
                    start.await(10, TimeUnit.SECONDS)
                    pushRawToUat(step)
                }
            }
        start.countDown()
        val answers = futures.map { it.get(30, TimeUnit.SECONDS) }

        assertSoftly {
            answers.forEach { (status, body) -> withClue("concurrent push: $body") { status shouldBe 200 } }
            answers[0].second["data"] shouldBe answers[1].second["data"]
            answers[0].second["data"]["objects"].single()["object_created"].asBoolean() shouldBe true
            uatJdbc.scalar("SELECT COUNT(*) FROM templates WHERE name = '$tplId'").toInt() shouldBe 1
            uatAcceptedCount() shouldBe auditBefore + 1
        }
    }

    @Test
    @Order(3)
    fun `changed bytes under same operation_id and step_id refuse receipt_conflict, and changed actor refuses resume`() {
        val tplId = "test/tx_conflict_bytes.sql"
        val opId = UUID.randomUUID().toString()
        val step1 = templatePushStep(tplId, "SELECT 1 AS a", operationId = opId)
        val (okStatus, okBody) = pushRawToUat(step1)
        withClue("initial commit: $okBody") { okStatus shouldBe 200 }
        val auditAfter = uatAcceptedCount()

        // Same operation_id + step_id with different body content and freshly signed payload_sha256 -> receipt_conflict.
        val altered = templatePushStep(tplId, "SELECT 2 AS a", operationId = opId)
        val (conflictStatus, conflictBody) = pushRawToUat(altered)
        assertSoftly {
            withClue("changed bytes same IDs: $conflictBody") {
                conflictStatus shouldBe 409
                conflictBody["error"]["code"].asText() shouldBe "pipeline.promotion.receipt_conflict"
            }
            uatAcceptedCount() shouldBe auditAfter
        }

        // Changed actor attempting to resume another user's operation is refused.
        val devWsId = UUID.fromString(devJdbc.scalar("SELECT id::text FROM workspaces WHERE name = '$WORKSPACE'"))
        val otherActor = UUID.randomUUID()
        val existingOp =
            UUID.fromString(devJdbc.scalar("SELECT operation_id::text FROM promotion_send ORDER BY updated_at DESC LIMIT 1"))
        val actorRefusal =
            shouldThrow<co.datapipelines.typesystem.DatapipelinesException> {
                devPromotionService().resumeOperation(devWsId, WORKSPACE, otherActor, existingOp)
            }
        actorRefusal.code shouldBe "auth.promotion.key_invalid"
    }

    @Test
    @Order(4)
    fun `changed-datasource replay returns stored receipt and unchanged new-operation without repeating customer checks`() {
        val checkTpl = "test/tx_check_tpl.sql"
        createAndReleaseTemplateOn(portDev, checkTpl, "SELECT 1 AS n")
        val checkPipe = "test/tx_checked_pipe"
        // Seed H2 check table on uat with 1 row so initial push passes its release check.
        setUatCheckRows(1)
        // First land template on uat via direct push.
        val tplStep = templatePushStep(checkTpl, "SELECT 1 AS n")
        pushRawToUat(tplStep).first shouldBe 200
        val pipeStep = checkedPipelinePushStep(checkPipe, checkTpl)

        val (firstStatus, firstBody) = pushRawToUat(pipeStep)
        withClue("checked pipeline lands while check table has 1 row: $firstBody") { firstStatus shouldBe 200 }
        val auditAfterFirst = uatAcceptedCount()

        // Break the customer check table on uat (0 rows -> check would fail on any absent release).
        setUatCheckRows(0)
        // Control: a brand new checked pipeline fails with pipeline.check.failed.
        val controlStep = checkedPipelinePushStep("test/tx_checked_control", checkTpl)
        val (ctrlStatus, ctrlBody) = pushRawToUat(controlStep)
        withClue("control fails check: $ctrlBody") {
            ctrlStatus shouldBe 409
            ctrlBody["error"]["code"].asText() shouldBe "pipeline.check.failed"
        }

        // Exact replay of committed step succeeds with 0 new audits and no customer check failure.
        val (replayStatus, replayBody) = pushRawToUat(pipeStep)
        assertSoftly {
            withClue("exact replay: $replayBody") { replayStatus shouldBe 200 }
            replayBody["data"] shouldBe firstBody["data"]
            uatAcceptedCount() shouldBe auditAfterFirst
        }

        // New operation carrying the same already-stored version answers unchanged with no customer check failure.
        val newOpStep =
            pipeStep.deepCopy().apply {
                put("operation_id", UUID.randomUUID().toString())
                PromotionEnvelopeV1Helper.signStep(this)
            }
        val (unchangedStatus, unchangedBody) = pushRawToUat(newOpStep)
        assertSoftly {
            withClue("new operation unchanged: $unchangedBody") { unchangedStatus shouldBe 200 }
            unchangedBody["data"]["objects"].single()["outcomes"].single()["result"].asText() shouldBe "unchanged"
            uatAcceptedCount() shouldBe auditAfterFirst + 1
        }
    }

    @Test
    @Order(5)
    fun `A3 reconcile_only settlement proves both lock orders - settle wins and data wins`() {
        assertSettleWinsLockOrder()
        assertDataWinsLockOrder()
    }

    private fun assertSettleWinsLockOrder() {
        val opA = UUID.randomUUID().toString()
        val tplA = "test/tx_settle_wins.sql"
        val dataA = templatePushStep(tplA, "SELECT 10 AS n", operationId = opA)
        val settleA =
            PromotionEnvelopeV1Helper
                .reconcileRequest(
                    workspace = WORKSPACE,
                    sourceEnv = "dev",
                    operationId = opA,
                    stepId = 1,
                    planSha256 = dataA["plan_sha256"].asText(),
                ).put("payload_sha256", dataA["payload_sha256"].asText())

        inventoryLookupOnUat(opA, 1)["data"]["receipt"].isNull shouldBe true

        val (settleStatus, settleBody) = pushRawToUat(settleA)
        withClue("settle wins: $settleBody") {
            settleStatus shouldBe 200
            settleBody["data"]["reconcile_only"].asBoolean() shouldBe true
            settleBody["data"]["result"].asText() shouldBe "stopped"
        }

        val (retrySettleStatus, retrySettleBody) = pushRawToUat(settleA)
        retrySettleStatus shouldBe 200
        retrySettleBody["data"] shouldBe settleBody["data"]

        val (lateMatchStatus, lateMatchBody) = pushRawToUat(dataA)
        assertSoftly {
            withClue("late matching data push: $lateMatchBody") {
                lateMatchStatus shouldBe 409
                lateMatchBody["error"]["code"].asText() shouldBe "pipeline.promotion.target_changed"
            }
            uatJdbc.scalar("SELECT COUNT(*) FROM templates WHERE name = '$tplA'").toInt() shouldBe 0
        }

        val changedDigestA =
            templatePushStep(tplA, "SELECT 99 AS n", operationId = opA).apply {
                put("plan_sha256", dataA["plan_sha256"].asText())
                put("payload_sha256", PromotionEnvelopeV1Helper.signStep(this.deepCopy())["payload_sha256"].asText())
            }
        val (lateConflictStatus, lateConflictBody) = pushRawToUat(changedDigestA)
        withClue("late changed-digest push: $lateConflictBody") {
            lateConflictStatus shouldBe 409
            lateConflictBody["error"]["code"].asText() shouldBe "pipeline.promotion.receipt_conflict"
        }

        val freshA = templatePushStep(tplA, "SELECT 10 AS n")
        val (freshStatus, freshBody) = pushRawToUat(freshA)
        withClue("fresh operation after stop: $freshBody") { freshStatus shouldBe 200 }
        uatJdbc.scalar("SELECT COUNT(*) FROM templates WHERE name = '$tplA'").toInt() shouldBe 1
    }

    private fun assertDataWinsLockOrder() {
        val opB = UUID.randomUUID().toString()
        val tplB = "test/tx_data_wins.sql"
        val dataB = templatePushStep(tplB, "SELECT 20 AS n", operationId = opB)
        val settleB =
            PromotionEnvelopeV1Helper
                .reconcileRequest(
                    workspace = WORKSPACE,
                    sourceEnv = "dev",
                    operationId = opB,
                    stepId = 1,
                    planSha256 = dataB["plan_sha256"].asText(),
                ).put("payload_sha256", dataB["payload_sha256"].asText())

        val auditBeforeB = uatAcceptedCount()
        val (dataBStatus, dataBBody) = pushRawToUat(dataB)
        withClue("data push wins: $dataBBody") { dataBStatus shouldBe 200 }

        // reconcile_only arriving after data push returns the WINNING StepReceipt (not stopped), 0 extra audits.
        val (settleBStatus, settleBBody) = pushRawToUat(settleB)
        assertSoftly {
            withClue("reconcile_only returns winning receipt: $settleBBody") { settleBStatus shouldBe 200 }
            settleBBody["data"] shouldBe dataBBody["data"]
            settleBBody["data"].has("reconcile_only") shouldBe false
            uatAcceptedCount() shouldBe auditBeforeB + 1
            uatJdbc.scalar("SELECT COUNT(*) FROM templates WHERE name = '$tplB'").toInt() shouldBe 1
        }
    }

    @Test
    @Order(6)
    fun `submission_id deduplicates double-click with same selection and refuses changed selection`() {
        val tplSub = "test/tx_submission_id.sql"
        createAndReleaseTemplateOn(portDev, tplSub, "SELECT 77 AS n")
        val devWsId = UUID.fromString(devJdbc.scalar("SELECT id::text FROM workspaces WHERE name = '$WORKSPACE'"))
        val submissionId = UUID.randomUUID()
        val selection = mapOf(FamilyKey.TEMPLATE to listOf(tplSub))

        val first =
            devPromotionService().promoteSelection(
                workspaceId = devWsId,
                workspaceName = WORKSPACE,
                actor = ADMIN_USER_ID,
                lensed = false,
                selection = selection,
                submissionId = submissionId,
            )
        first.state shouldBe PromotionRun.STATE_COMPLETED
        val auditAfterFirst = uatAcceptedCount()

        // Same submission_id + same selection -> returns same operation_id without a new push or audit.
        val second =
            devPromotionService().promoteSelection(
                workspaceId = devWsId,
                workspaceName = WORKSPACE,
                actor = ADMIN_USER_ID,
                lensed = false,
                selection = selection,
                submissionId = submissionId,
            )
        assertSoftly {
            second.runId shouldBe first.runId
            second.state shouldBe PromotionRun.STATE_COMPLETED
            uatAcceptedCount() shouldBe auditAfterFirst
        }

        // Same submission_id + DIFFERENT selection -> refused 409 target_changed.
        val refused =
            shouldThrow<co.datapipelines.typesystem.DatapipelinesException> {
                devPromotionService().promoteSelection(
                    workspaceId = devWsId,
                    workspaceName = WORKSPACE,
                    actor = ADMIN_USER_ID,
                    lensed = false,
                    selection = mapOf(FamilyKey.TEMPLATE to listOf("test/tx_other_selection.sql")),
                    submissionId = submissionId,
                )
            }
        refused.code shouldBe "pipeline.promotion.target_changed"
    }

    @Test
    @Order(7)
    fun `interrupted middle step survives BOTH target restart and sender restart, retaining earlier receipt and completing cleanly`() {
        val tplMid = "test/tx_mid_leaf.sql"
        val pipeMid = "test/tx_mid_pipe"
        createAndReleaseTemplateOn(portDev, tplMid, "SELECT 88 AS n")
        createAndReleasePipelineOn(portDev, pipeMid, tplMid)

        relay.reset()
        relay.dropReplyOnPushNumber.set(2)
        val devWsId = UUID.fromString(devJdbc.scalar("SELECT id::text FROM workspaces WHERE name = '$WORKSPACE'"))
        val initial =
            devPromotionService().promoteSelection(
                workspaceId = devWsId,
                workspaceName = WORKSPACE,
                actor = ADMIN_USER_ID,
                lensed = false,
                selection = mapOf(FamilyKey.PIPELINE to listOf(pipeMid)),
            )
        initial.state shouldBe PromotionRun.STATE_UNKNOWN
        initial.applied.size shouldBe 1
        val auditBeforeRestart = uatAcceptedCount()

        // Restart BOTH target and sender over the same Postgres/Redis instances.
        relay.reset()
        restartUat()
        restartDev()

        val resumed =
            devPromotionService().resumeOperation(
                workspaceId = devWsId,
                workspaceName = WORKSPACE,
                actor = ADMIN_USER_ID,
                operationId = UUID.fromString(initial.runId),
            )
        assertSoftly {
            resumed.state shouldBe PromotionRun.STATE_COMPLETED
            resumed.applied.size shouldBe 2
            resumed.applied[0].retained shouldBe true
            resumed.applied[1]
                .receipt.objects
                .single()
                .objectCreated shouldBe true
            resumed.applied[1]
                .receipt.objects
                .single()
                .outcomes
                .single()
                .result shouldBe PromotionWire.RESULT_ADDED
            uatAcceptedCount() shouldBe auditBeforeRestart
            devJdbc.scalar("SELECT step_pushes_json::text FROM promotion_send WHERE operation_id = '${initial.runId}'") shouldBe "[]"
        }
    }

    @Test
    @Order(8)
    fun `size bound rejects oversized payload before partial work or audit`() {
        val auditBefore = uatAcceptedCount()
        val hugeBody = "SELECT '${"a".repeat(2_200_000)}' AS big"
        val oversized = templatePushStep("test/tx_oversized.sql", hugeBody)
        val (status, body) = pushRawToUat(oversized)
        assertSoftly {
            withClue("oversized payload rejected: $body") { status shouldBe 413 }
            body.at("/error/code").asText() shouldBe "request.body_too_large"
            uatJdbc.scalar("SELECT COUNT(*) FROM templates WHERE name = 'test/tx_oversized.sql'").toInt() shouldBe 0
            uatAcceptedCount() shouldBe auditBefore
        }
    }

    /** Every row an accepted push may write on uat, as one line. */
    private fun uatRows(): String =
        listOf("template_versions", "promotion_staged_version", "promotion_receive", "promotion_receipt", "audit_log")
            .joinToString(" ") { table ->
                val where = if (table == "audit_log") " WHERE event = 'auth.promotion.accepted'" else ""
                "$table=${uatJdbc.scalar("SELECT COUNT(*) FROM $table$where")}"
            }

    @Test
    @Order(9)
    fun `A3b a push past a canonical bound is a coded malformed step that names the bound and writes nothing`() {
        val before = uatRows()
        val deep = "[".repeat(DEEP_PAYLOAD) + "]".repeat(DEEP_PAYLOAD)
        val expanding = List(EXPANDING_NUMBERS) { "1e1000" }.joinToString(",", "[", "]")
        val cases =
            mapOf(
                "max_numeric_digits" to "1e2000",
                "unpaired_surrogate" to "\"\\ud800\"",
                "max_depth" to deep,
                // Small on the wire, and over this deployment's configured cap only once written in the canonical form.
                "max_request_bytes" to expanding,
            )
        cases.forEach { (limit, value) ->
            val step = mapper.writeValueAsString(templatePushStep("test/tx_bound.sql", "SELECT 1 AS n"))
            val raw = step.replaceFirst("\"payload\":{", "\"payload\":{\"extra\":$value,")
            check(raw != step && raw.length < REQUEST_CAP) { "the planted member did not land" }
            val (status, body) = pushTextToUat(raw)
            withClue("$limit answered $status $body") {
                status shouldBe 400
                body.at("/error/code").asText() shouldBe "pipeline.promotion.step_malformed"
                body.at("/error/details/reason").asText() shouldBe "entry_invalid"
                body.at("/error/details/limit").asText() shouldBe limit
            }
            withClue(limit) { uatRows() shouldBe before }
        }
    }

    @Test
    @Order(10)
    fun `A3c a plan whose third step is over the sender's configured cap is refused before any row or push`() {
        val names = listOf("a", "b", "c").map { "test/tx_cap_$it.sql" }
        createAndReleaseTemplateOn(portDev, names[0], "SELECT 1 AS n")
        createAndReleaseTemplateOn(portDev, names[1], "SELECT 2 AS n")
        // Fits the create's own request, and passes the cap once the envelope is around it.
        createAndReleaseTemplateOn(portDev, names[2], "SELECT '${"x".repeat(REQUEST_CAP - CREATE_OVERHEAD)}' AS n")
        relay.reset()
        val sendsBefore = devJdbc.scalar("SELECT COUNT(*) FROM promotion_send")
        val before = uatRows()

        val refused =
            shouldThrow<co.datapipelines.web.api.ApiException> {
                devPromotionService().promoteSelection(
                    workspaceId = devWorkspaceId(),
                    workspaceName = WORKSPACE,
                    actor = ADMIN_USER_ID,
                    lensed = false,
                    selection = mapOf(FamilyKey.TEMPLATE to names),
                )
            }

        assertSoftly {
            refused.code shouldBe "pipeline.promotion.plan_limit_exceeded"
            refused.details shouldBe mapOf("limit" to "max_request_bytes", "maximum" to REQUEST_CAP)
            relay.pushCount.get() shouldBe 0
            devJdbc.scalar("SELECT COUNT(*) FROM promotion_send") shouldBe sendsBefore
            uatRows() shouldBe before
        }
    }

    @Test
    @Order(11)
    fun `A4b an exposure read the database cannot answer in time is refused 503, writes nothing and leaves the step next`() {
        val operationId = UUID.randomUUID().toString()
        val (first, second) =
            PromotionEnvelopeV1Helper.signPlan(
                listOf("a", "b").mapIndexed { i, name ->
                    templatePushStep("test/tx_walk_$name.sql", "SELECT $i AS n", operationId).put("step_id", i + 1)
                },
            )
        pushRawToUat(first).first shouldBe 200
        val before = uatRows()

        val (status, body, retryAfter) = uatJdbc.holdingTable("schedules") { pushForRetryAfter(second) }

        withClue("answered $status $body") {
            status shouldBe 503
            body.at("/error/code").asText() shouldBe "template.release.metadata_unavailable"
            (retryAfter.toInt() > 0) shouldBe true
            uatRows() shouldBe before
            uatNextStep(operationId) shouldBe "2"
        }
        pushRawToUat(second).first shouldBe 200
        uatNextStep(operationId) shouldBe "3"
    }

    private fun threeStepPlan(
        name: String,
        operationId: String,
    ): List<ObjectNode> =
        PromotionEnvelopeV1Helper.signPlan(
            (1..3).map { step -> templatePushStep("test/${name}_$step.sql", "SELECT $step AS n", operationId).put("step_id", step) },
        )

    private fun settlementOf(step: JsonNode): ObjectNode =
        PromotionEnvelopeV1Helper
            .reconcileRequest(WORKSPACE, "dev", step["operation_id"].asText(), step["step_id"].asInt(), step["plan_sha256"].asText())
            .put("payload_sha256", step["payload_sha256"].asText())

    @Test
    @Order(12)
    fun `A6a an operation bound to another peer answers no replay, data step, settlement or lookup, and writes nothing`() {
        val operationId = UUID.randomUUID().toString()
        val plan = threeStepPlan("tx_peer", operationId)
        val accepted = pushRawToUat(plan[0]).also { it.first shouldBe 200 }.second["data"]
        val before = uatRows()
        val where = "WHERE operation_id = '$operationId'"
        mapOf("peer_key_id" to "another-key", "peer_actor_id" to "$ADMIN_USER_ID", "target_deployment" to "another-target")
            .forEach { (column, other) ->
                val own = uatJdbc.scalar("SELECT $column::text FROM promotion_receive $where")
                uatJdbc.execute("UPDATE promotion_receive SET $column = '$other' $where")
                assertSoftly {
                    mapOf("replay" to plan[0], "data step" to plan[1], "settlement" to settlementOf(plan[1])).forEach { (what, body) ->
                        val (status, answer) = pushRawToUat(body)
                        withClue("$what of an operation whose $column is another's: $answer") {
                            status shouldBe 401
                            answer.at("/error/code").asText() shouldBe "auth.promotion.key_invalid"
                            answer.toString() shouldNotContain other
                        }
                    }
                    withClue("the lookup must not say that a receipt exists") {
                        inventoryLookupOnUat(operationId, 1)["data"]["receipt"].isNull shouldBe true
                    }
                    uatRows() shouldBe before
                    receiveRow(operationId) shouldBe "2|-"
                }
                uatJdbc.execute("UPDATE promotion_receive SET $column = '$own' $where")
            }
        pushRawToUat(plan[0]).second["data"] shouldBe accepted
    }

    @Test
    @Order(13)
    fun `A6a a step out of its order is refused with the step the operation expects, and writes nothing`() {
        val operationId = UUID.randomUUID().toString()
        val plan = threeStepPlan("tx_order", operationId)

        fun refusedExpecting(
            step: JsonNode,
            expected: Int,
        ) {
            val before = uatRows()
            val (status, answer) = pushRawToUat(step)
            withClue("step ${step["step_id"]} while $expected is expected: $answer") {
                status shouldBe 409
                answer.at("/error/code").asText() shouldBe "pipeline.promotion.target_changed"
                answer.at("/error/details/expected_step").asInt() shouldBe expected
                uatRows() shouldBe before
            }
        }
        refusedExpecting(plan[1], expected = 1)
        pushRawToUat(plan[0]).first shouldBe 200
        refusedExpecting(plan[2], expected = 2)
        pushRawToUat(plan[1]).first shouldBe 200
        pushRawToUat(plan[2]).first shouldBe 200
        receiveRow(operationId) shouldBe "4|-"
    }

    @Test
    @Order(14)
    fun `A6a an exact replay answers the stored receipt though the release has changed since, and a new operation conflicts`() {
        val template = "test/tx_replay_first.sql"
        val step = templatePushStep(template, "SELECT 1 AS n")
        val accepted = pushRawToUat(step).also { it.first shouldBe 200 }.second["data"]
        val before = uatRows()

        val (replay, fresh) =
            withRowChanged(uatJdbc, "body_hash", "'${"b".repeat(64)}'", template) {
                pushRawToUat(step) to pushRawToUat(templatePushStep(template, "SELECT 1 AS n"))
            }

        assertSoftly {
            withClue("the exact replay: ${replay.second}") {
                replay.first shouldBe 200
                replay.second["data"] shouldBe accepted
            }
            withClue("the control, a new operation over the changed release: ${fresh.second}") { fresh.first shouldBe 409 }
            uatRows() shouldBe before
        }
    }

    @Test
    @Order(15)
    fun `A6a a staged release stays staged, and what pins it is staged, whatever a later sender asks for`() {
        val template = "test/tx_staged_once.sql"
        val pipeline = "test/tx_staged_parent"
        setUatCheckRows(1)
        val staged = PromotionEnvelopeV1Helper.signStep(templatePushStep(template, "SELECT 1 AS n").put("stage_required", true))
        val hash = staged["entries"][0]["body_hash"].asText()

        val (firstStatus, first) = pushRawToUat(staged)
        val (againStatus, again) = pushRawToUat(templatePushStep(template, "SELECT 1 AS n"))
        val (parentStatus, parent) = pushRawToUat(checkedPipelinePushStep(pipeline, template, templateHash = hash))

        fun outcome(answer: JsonNode): String =
            answer["data"]["objects"][0]["outcomes"][0].let { "${it["result"].asText()} ${it["visibility"].asText()}" }
        assertSoftly {
            withClue("asked for staged: $first") { firstStatus to outcome(first) shouldBe (200 to "added staged") }
            withClue("a new operation that does not ask for it: $again") {
                againStatus to outcome(again) shouldBe
                    (200 to "unchanged staged")
            }
            withClue("the pipeline that pins it, not asked for either: $parent") {
                parentStatus to outcome(parent) shouldBe (200 to "added staged")
            }
            uatJdbc.scalar("SELECT COUNT(*) FROM templates WHERE name = '$template'") shouldBe "0"
            uatJdbc.scalar("SELECT COUNT(*) FROM pipelines WHERE name = '$pipeline'") shouldBe "0"
            uatJdbc.scalar(
                "SELECT string_agg(family, ',' ORDER BY family) FROM promotion_staged_version " +
                    "WHERE logical_name IN ('$template', '$pipeline')",
            ) shouldBe "pipeline,template"
        }
    }

    private fun uatNextStep(operationId: String): String =
        uatJdbc.scalar("SELECT next_expected_step FROM promotion_receive WHERE operation_id = '$operationId'")

    private fun pushForRetryAfter(body: JsonNode): Triple<Int, JsonNode, String> {
        val answer = postToUat(mapper.writeValueAsString(body))
        return Triple(answer.statusCode(), mapper.readTree(answer.body()), answer.headers().firstValue("Retry-After").orElse("0"))
    }

    /** The sender's durable row of [operationId], as `status|pending_step|pending_intent`. */
    private fun sendRow(operationId: String): String =
        devJdbc.scalar(
            "SELECT status || '|' || COALESCE(pending_step::text, '-') || '|' || COALESCE(pending_intent, '-') " +
                "FROM promotion_send WHERE operation_id = '$operationId'",
        )

    private fun devWorkspaceId(): UUID = UUID.fromString(devJdbc.scalar("SELECT id::text FROM workspaces WHERE name = '$WORKSPACE'"))

    private fun promote(
        family: FamilyKey,
        id: String,
    ): PromotionRun =
        devPromotionService().promoteSelection(
            workspaceId = devWorkspaceId(),
            workspaceName = WORKSPACE,
            actor = ADMIN_USER_ID,
            lensed = false,
            selection = mapOf(family to listOf(id)),
        )

    private fun promoteTemplate(name: String): PromotionRun = promote(FamilyKey.TEMPLATE, name)

    private fun promotePipeline(name: String): PromotionRun = promote(FamilyKey.PIPELINE, name)

    private fun resume(operationId: String): PromotionRun =
        devPromotionService().resumeOperation(devWorkspaceId(), WORKSPACE, ADMIN_USER_ID, UUID.fromString(operationId))

    private fun incompleteIds(): List<String> =
        devPromotionService().incompleteOperations(devWorkspaceId(), ADMIN_USER_ID).map { it.operationId }

    /** What uat durably holds of [operationId] and of template [name]: audits, receipts and release rows. */
    private fun uatEffects(
        operationId: String,
        name: String,
    ): String {
        val audits =
            uatJdbc.scalar(
                "SELECT COUNT(*) FROM audit_log WHERE event = 'auth.promotion.accepted' AND details_json->>'operation_id' = '$operationId'",
            )
        val receipts = uatJdbc.scalar("SELECT COUNT(*) FROM promotion_receipt WHERE operation_id = '$operationId'")
        val releases =
            uatJdbc.scalar(
                "SELECT COUNT(*) FROM template_versions tv JOIN templates t ON t.id = tv.template_id WHERE t.name = '$name'",
            )
        return "audits=$audits receipts=$receipts releases=$releases"
    }

    /** The one sentence `/promotion` renders for [run]'s totals. */
    private fun renderedTotals(run: PromotionRun): String =
        PromotionResultView.of(PromotionRunFlash.Content.Run(run.asTree())).toast.message

    @Test
    @Order(20)
    fun `A1a a resend that cannot connect stays unknown, resumable and listed, and a later press completes it once`() {
        val tpl = "test/tx_resend_unreachable.sql"
        createAndReleaseTemplateOn(portDev, tpl, "SELECT 201 AS n")
        relay.reset()
        relay.holdRequestOnPushNumber.set(1) // the request never reaches uat: the sender cannot know
        val first = promoteTemplate(tpl)
        first.state shouldBe PromotionRun.STATE_UNKNOWN
        sendRow(first.runId) shouldBe "unknown|1|send"

        relay.stopAcceptingAfterLookup.set(true)
        val unreachable = resume(first.runId)
        relay.acceptAgain()
        assertSoftly {
            withClue("a resend that could not connect is not an outcome of the step") {
                unreachable.state shouldBe PromotionRun.STATE_UNKNOWN
            }
            sendRow(first.runId) shouldBe "unknown|1|send"
            incompleteIds() shouldContain first.runId
            relay.dataPushes.size shouldBe 1
        }

        val completed = resume(first.runId)
        assertSoftly {
            completed.state shouldBe PromotionRun.STATE_COMPLETED
            uatEffects(first.runId, tpl) shouldBe "audits=1 receipts=1 releases=1"
            incompleteIds() shouldNotContain first.runId
        }
    }

    @Test
    @Order(21)
    fun `A1b a refused resend settles before it can end, so the original that commits late is counted once`() {
        val tpl = "test/tx_resend_refused.sql"
        createAndReleaseTemplateOn(portDev, tpl, "SELECT 202 AS n")
        relay.reset()
        relay.holdRequestOnPushNumber.set(1)
        val first = promoteTemplate(tpl)
        first.state shouldBe PromotionRun.STATE_UNKNOWN

        val refused = uatJdbc.holdingWorkspaceRow(WORKSPACE) { resume(first.runId) }
        val rowAfterRefusal = sendRow(first.runId)
        val (originalStatus, originalBody) = relay.forwardHeld()
        withClue("the original request commits once the row is free: $originalBody") { originalStatus shouldBe 200 }
        assertSoftly {
            withClue("uat stores the release (${uatEffects(first.runId, tpl)}), so the sender must not have ended the step") {
                refused.state shouldBe PromotionRun.STATE_UNKNOWN
                rowAfterRefusal shouldBe "unknown|1|settle"
            }
        }

        val completed = resume(first.runId)
        assertSoftly {
            completed.state shouldBe PromotionRun.STATE_COMPLETED
            uatEffects(first.runId, tpl) shouldBe "audits=1 receipts=1 releases=1"
            completed.applied.size shouldBe 1
            renderedTotals(completed) shouldBe "1 release(s) added, 0 unchanged across 1 step(s)."
        }
    }

    /** Runs [block] while dev's stored body of template [name] differs from the one the saved step was built from. */
    private fun <T> withSourceBodyChanged(
        name: String,
        block: () -> T,
    ): T = withRowChanged(devJdbc, "body", "'SELECT 0 AS drifted'", name, block)

    /** Sets [column] of template [name]'s one version on [jdbc] for [block], then puts the original back. */
    private fun <T> withRowChanged(
        jdbc: Jdbc,
        column: String,
        sqlValue: String,
        name: String,
        block: () -> T,
    ): T {
        val where = "WHERE version = 1 AND template_id = (SELECT id FROM templates WHERE name = '$name')"
        val original = jdbc.scalar("SELECT $column FROM template_versions $where")
        jdbc.execute("UPDATE template_versions SET $column = $sqlValue $where")
        try {
            return block()
        } finally {
            jdbc.execute("UPDATE template_versions SET $column = '${original.replace("'", "''")}' $where")
        }
    }

    private fun receiveRow(operationId: String): String =
        uatJdbc.scalar(
            "SELECT next_expected_step || '|' || COALESCE(stopped_step::text, '-') FROM promotion_receive " +
                "WHERE operation_id = '$operationId'",
        )

    /** Presses [name] and leaves step 1 unanswered, its request kept at the relay. */
    private fun uncertainTemplateSend(name: String): PromotionRun {
        createAndReleaseTemplateOn(portDev, name, "SELECT 203 AS n")
        relay.reset()
        relay.holdRequestOnPushNumber.set(1)
        return promoteTemplate(name).also { it.state shouldBe PromotionRun.STATE_UNKNOWN }
    }

    @Test
    @Order(22)
    fun `A1c drift after a null lookup settles, and the settlement's stopped marker ends the step with nothing stored`() {
        val tpl = "test/tx_settle_stopped.sql"
        val first = uncertainTemplateSend(tpl)
        val settled = withSourceBodyChanged(tpl) { resume(first.runId) }
        val (lateStatus, lateBody) = relay.forwardHeld()
        assertSoftly {
            settled.state shouldBe PromotionRun.STATE_STOPPED
            sendRow(first.runId) shouldBe "stopped|-|-"
            receiveRow(first.runId) shouldBe "1|1"
            relay.dataPushes.size shouldBe 1
            relay.settlements.size shouldBe 1
            withClue("the original after the settlement: $lateBody") {
                lateStatus shouldBe 409
                lateBody["error"]["code"].asText() shouldBe "pipeline.promotion.target_changed"
            }
            uatEffects(first.runId, tpl) shouldBe "audits=0 receipts=0 releases=0"
        }
    }

    @Test
    @Order(23)
    fun `A1c drift after a null lookup settles, and an original that committed first wins and is counted once`() {
        val tpl = "test/tx_settle_original_wins.sql"
        val first = uncertainTemplateSend(tpl)
        relay.forwardHeldBeforePushNumber.set(2) // the settlement is push 2: the original commits just before it
        val settled = withSourceBodyChanged(tpl) { resume(first.runId) }
        assertSoftly {
            settled.state shouldBe PromotionRun.STATE_COMPLETED
            relay.settlements.size shouldBe 1
            receiveRow(first.runId) shouldBe "2|-"
            uatEffects(first.runId, tpl) shouldBe "audits=1 receipts=1 releases=1"
            renderedTotals(settled) shouldBe "1 release(s) added, 0 unchanged across 1 step(s)."
        }
    }

    @Test
    @Order(24)
    fun `A1d a lost settlement answer stays unknown and the next press sends the settlement alone`() {
        val tpl = "test/tx_settle_reply_lost.sql"
        val first = uncertainTemplateSend(tpl)
        relay.dropReplyOnPushNumber.set(2)
        val lost = withSourceBodyChanged(tpl) { resume(first.runId) }
        assertSoftly {
            lost.state shouldBe PromotionRun.STATE_UNKNOWN
            sendRow(first.runId) shouldBe "unknown|1|settle"
        }

        relay.reset()
        val settled = resume(first.runId) // the source is whole again: an intent to settle never turns back into a push
        assertSoftly {
            relay.settlements.size shouldBe 1
            relay.dataPushes.size shouldBe 0
            settled.state shouldBe PromotionRun.STATE_STOPPED
            sendRow(first.runId) shouldBe "stopped|-|-"
            uatEffects(first.runId, tpl) shouldBe "audits=0 receipts=0 releases=0"
        }
    }

    @Test
    @Order(25)
    fun `A1e a failed receipt lookup leaves the send pending and pushes nothing`() {
        val tpl = "test/tx_lookup_fails.sql"
        val first = uncertainTemplateSend(tpl)
        relay.reset()
        relay.failReceiptLookups.set(true)
        val failed = resume(first.runId)
        relay.failReceiptLookups.set(false)
        assertSoftly {
            failed.state shouldBe PromotionRun.STATE_UNKNOWN
            sendRow(first.runId) shouldBe "unknown|1|send"
            relay.pushCount.get() shouldBe 0
        }
        resume(first.runId).state shouldBe PromotionRun.STATE_COMPLETED
    }

    @Test
    @Order(26)
    fun `A1f and A1g a changed source pin settles the step, a fresh operation then completes, and earlier receipts replay`() {
        val tpl = "test/tx_pin_source.sql"
        val pipe = "test/tx_pin_source_pipe"
        createAndReleaseTemplateOn(portDev, tpl, "SELECT 204 AS n")
        createAndReleasePipelineOn(portDev, pipe, tpl)
        relay.reset()
        relay.holdRequestOnPushNumber.set(2)
        val first = promotePipeline(pipe)
        first.state shouldBe PromotionRun.STATE_UNKNOWN
        first.applied.size shouldBe 1
        val earlier = relay.dataPushes.first()

        val drifted = withRowChanged(devJdbc, "body_hash", "'${"a".repeat(64)}'", tpl) { resume(first.runId) }
        assertSoftly {
            withClue("A1g, the saved pin's hash differs from the source's: settled, never sent again") {
                drifted.state shouldBe PromotionRun.STATE_STOPPED
                relay.dataPushes.size shouldBe 2
                relay.settlements.size shouldBe 1
                receiveRow(first.runId) shouldBe "2|2"
            }
        }

        val fresh = promotePipeline(pipe)
        val (replayStatus, replayBody) = pushRawToUat(earlier)
        assertSoftly {
            fresh.state shouldBe PromotionRun.STATE_COMPLETED
            fresh.runId shouldNotBe first.runId
            withClue("step 1 of the stopped operation replays: $replayBody") {
                replayStatus shouldBe 200
                replayBody["data"]["operation_id"].asText() shouldBe first.runId
            }
            uatEffects(first.runId, tpl) shouldBe "audits=1 receipts=1 releases=1"
        }
    }

    @Test
    @Order(27)
    fun `A1g a pin the target lost or stores with other content settles the step instead of sending it again`() {
        val cases =
            mapOf<String, (String) -> Unit>(
                "test/tx_pin_gone" to { tpl -> uatJdbc.execute("DELETE FROM templates WHERE name = '$tpl'") },
                "test/tx_pin_other" to { tpl ->
                    uatJdbc.execute(
                        "UPDATE template_versions SET body_hash = '${"b".repeat(64)}' " +
                            "WHERE template_id = (SELECT id FROM templates WHERE name = '$tpl')",
                    )
                },
            )
        cases.forEach { (name, change) ->
            val tpl = "$name.sql"
            createAndReleaseTemplateOn(portDev, tpl, "SELECT 205 AS n")
            createAndReleasePipelineOn(portDev, "${name}_pipe", tpl)
            relay.reset()
            promoteTemplate(tpl).state shouldBe PromotionRun.STATE_COMPLETED // another operation brought the pin
            relay.reset()
            relay.holdRequestOnPushNumber.set(1)
            val first = promotePipeline("${name}_pipe")
            first.state shouldBe PromotionRun.STATE_UNKNOWN
            change(tpl)
            assertSettledWithoutResend(name, first.runId, resume(first.runId))
        }
    }

    @Test
    @Order(28)
    fun `A1g a target that lost an API capability settles the endpoint step instead of sending it again`() {
        val tpl = "test/tx_caps.sql"
        val pipe = "test/tx_caps_pipe"
        createAndReleaseTemplateOn(portDev, tpl, "SELECT 206 AS n")
        createAndReleasePipelineOn(portDev, pipe, tpl)
        relay.reset()
        promotePipeline(pipe).state shouldBe PromotionRun.STATE_COMPLETED
        val losses =
            mapOf<String, (ObjectNode) -> Unit>(
                "exact_pin" to { it.put("exact_pin", false) },
                "request_body_modes" to { it.putArray("request_body_modes") },
                "methods" to { it.putArray("methods").add("POST") },
            )
        losses.forEach { (capability, lose) ->
            val path = "/txcaps/v1/${capability.replace('_', '-')}"
            publishEndpointOn(portDev, path, pipe)
            relay.reset()
            relay.holdRequestOnPushNumber.set(1)
            val selected = PromotionIdentities.legacyIdOf(FamilyKey.API_ENDPOINT, LogicalObjectKey.of(path, "GET"))
            val first = promote(FamilyKey.API_ENDPOINT, selected)
            first.state shouldBe PromotionRun.STATE_UNKNOWN
            relay.rewriteInventory = { data -> lose(data["families"]["api_endpoint"]["capabilities"] as ObjectNode) }
            assertSettledWithoutResend(capability, first.runId, resume(first.runId))
        }
    }

    /** Every receipt uat stores of [operationId], as its exact bytes: a later push must change none of them. */
    private fun uatReceipts(operationId: String): String =
        uatJdbc.scalar(
            "SELECT COALESCE(string_agg(step_id || ':' || encode(receipt_bytes, 'hex'), ' ' ORDER BY step_id), '-') " +
                "FROM promotion_receipt WHERE operation_id = '$operationId'",
        )

    /** Runs [block] against a sender whose one wait for an answer is [CLIENT_WAIT], then boots the ordinary sender again. */
    private fun withShortClientWait(block: () -> Unit) {
        restartDev(ShortWait)
        try {
            block()
        } finally {
            relay.releaseReplies()
            restartDev()
        }
    }

    private fun awaitUntil(
        what: String,
        done: () -> Boolean,
    ) {
        val giveUp = System.nanoTime() + WAIT_CEILING.toNanos()
        while (!done()) {
            check(System.nanoTime() < giveUp) { "gave up waiting for: $what" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    /** A released template and pipeline on dev: one selection of two steps, the template first. */
    private fun twoStepPlanOnDev(name: String): Pair<String, String> {
        val template = "test/$name.sql"
        createAndReleaseTemplateOn(portDev, template, "SELECT 301 AS n")
        createAndReleasePipelineOn(portDev, "test/${name}_pipe", template)
        return template to "test/${name}_pipe"
    }

    @Test
    @Order(30)
    fun `A6c a proxy that holds the reply past the client's wait leaves the step unknown, and the next press recovers it`() {
        withShortClientWait {
            val (template, pipeline) = twoStepPlanOnDev("tx_proxy_timeout")
            relay.reset()
            relay.holdReplyOnPushNumber.set(2)

            val started = System.nanoTime()
            val first = promotePipeline(pipeline)
            val waited = Duration.ofNanos(System.nanoTime() - started)
            assertSoftly {
                withClue("the sender gave up by its own clock, while the proxy still held the answer") {
                    relay.openHolds.get() shouldBe 1
                    (waited >= CLIENT_WAIT) shouldBe true
                }
                first.state shouldBe PromotionRun.STATE_UNKNOWN
                first.applied.map { it.step.family } shouldBe listOf(FamilyKey.TEMPLATE)
                sendRow(first.runId) shouldBe "unknown|2|send"
                receiveRow(first.runId) shouldBe "3|-"
            }
            val receipts = uatReceipts(first.runId)
            val rows = uatRows()

            relay.releaseReplies()
            awaitUntil("the proxy to let go of the late answer") { relay.openHolds.get() == 0 }
            withClue("an answer that arrives after the sender gave up changes nothing") {
                sendRow(first.runId) shouldBe "unknown|2|send"
            }

            val completed = resume(first.runId)
            assertSoftly {
                completed.state shouldBe PromotionRun.STATE_COMPLETED
                renderedTotals(completed) shouldBe "2 release(s) added, 0 unchanged across 2 step(s)."
                withClue("recovered by its receipt: nothing was sent again") { relay.pushCount.get() shouldBe 2 }
                uatReceipts(first.runId) shouldBe receipts
                uatRows() shouldBe rows
                uatEffects(first.runId, template) shouldBe "audits=2 receipts=2 releases=1"
            }
        }
    }

    @Test
    @Order(31)
    fun `A6c a first push delayed until the sender moved on lands as a replay, with one effect and the receipts unchanged`() {
        withShortClientWait {
            val (template, pipeline) = twoStepPlanOnDev("tx_delayed_first")
            relay.reset()
            relay.holdRequestOnPushNumber.set(1)
            relay.keepHeldExchangeOpen.set(true)

            val first = promotePipeline(pipeline)
            assertSoftly {
                first.state shouldBe PromotionRun.STATE_UNKNOWN
                first.applied.size shouldBe 0
                relay.openHolds.get() shouldBe 1
                sendRow(first.runId) shouldBe "unknown|1|send"
                uatEffects(first.runId, template) shouldBe "audits=0 receipts=0 releases=0"
            }

            val completed = resume(first.runId)
            val receipts = uatReceipts(first.runId)
            val rows = uatRows()
            val (lateStatus, lateBody) = relay.forwardHeld()
            assertSoftly {
                completed.state shouldBe PromotionRun.STATE_COMPLETED
                relay.dataPushes.map { it["step_id"].asInt() } shouldBe listOf(1, 1, 2)
                withClue("the delayed original replays the stored receipt: $lateBody") {
                    lateStatus shouldBe 200
                    lateBody["data"]["step_id"].asInt() shouldBe 1
                    lateBody["data"] shouldBe inventoryLookupOnUat(first.runId, 1)["data"]["receipt"]
                }
                uatReceipts(first.runId) shouldBe receipts
                uatRows() shouldBe rows
                receiveRow(first.runId) shouldBe "3|-"
                uatEffects(first.runId, template) shouldBe "audits=2 receipts=2 releases=1"
                sendRow(first.runId) shouldBe "complete|-|-"
            }
        }
    }

    /** A plan of two template steps on uat whose first has landed, with the settlement request of its second. */
    private inner class ContendedStep(
        name: String,
    ) {
        val operationId = UUID.randomUUID().toString()
        val template = "test/${name}_b.sql"
        private val plan =
            PromotionEnvelopeV1Helper.signPlan(
                listOf("test/${name}_a.sql", template).mapIndexed { i, id ->
                    templatePushStep(id, "SELECT $i AS n", operationId).put("step_id", i + 1)
                },
            )
        val earlier = plan.first()
        val data = plan.last()
        val settlement: ObjectNode = settlementOf(data)
        val earlierAnswer: JsonNode = pushRawToUat(earlier).also { it.first shouldBe 200 }.second["data"]
    }

    /**
     * Sends [first] then [second] while the workspace row is held: each is seen waiting in `pg_stat_activity`, and the
     * second queued BEHIND the first, before the row is let go. Answers them in the order they were sent.
     */
    private fun contend(
        first: JsonNode,
        second: JsonNode,
    ): List<Pair<Int, JsonNode>> =
        uatJdbc
            .holdingWorkspaceRow(WORKSPACE) {
                val leading = CompletableFuture.supplyAsync { pushRawToUat(first) }
                awaitUntil("the first request to wait for the workspace row") { uatJdbc.workspaceWaiters().size == 1 }
                val leader = uatJdbc.workspaceWaiters().single().pid
                val following = CompletableFuture.supplyAsync { pushRawToUat(second) }
                awaitUntil("the second request to queue behind the first") {
                    uatJdbc.workspaceWaiters().any { it.pid != leader && leader in it.blockedBy }
                }
                withClue("neither request may have answered while the row was held") {
                    (leading.isDone || following.isDone) shouldBe false
                    uatJdbc.workspaceWaiters().size shouldBe 2
                }
                listOf(leading, following)
            }.map { it.get(WAIT_CEILING.toSeconds(), TimeUnit.SECONDS) }

    @Test
    @Order(32)
    fun `A6c a settlement queued ahead of its data step stops it, and the earlier receipt stays`() {
        val step = ContendedStep("tx_contend_settle")
        val receipts = uatReceipts(step.operationId)
        val rows = uatRows()

        val (settled, pushed) = contend(step.settlement, step.data)

        assertSoftly {
            withClue("the settlement: ${settled.second}") {
                settled.first shouldBe 200
                settled.second["data"]["result"].asText() shouldBe "stopped"
            }
            withClue("the data step behind it: ${pushed.second}") {
                pushed.first shouldBe 409
                pushed.second["error"]["code"].asText() shouldBe "pipeline.promotion.target_changed"
            }
            receiveRow(step.operationId) shouldBe "2|2"
            uatReceipts(step.operationId) shouldBe receipts
            uatRows() shouldBe rows
            uatEffects(step.operationId, step.template) shouldBe "audits=1 receipts=1 releases=0"
            pushRawToUat(step.earlier).second["data"] shouldBe step.earlierAnswer
            withClue("the marker is terminal: the same settlement answers the same") {
                pushRawToUat(step.settlement).second["data"] shouldBe settled.second["data"]
            }
        }
    }

    @Test
    @Order(33)
    fun `A6c a data step queued ahead of its settlement wins, and the settlement answers its receipt`() {
        val step = ContendedStep("tx_contend_data")

        val (pushed, settled) = contend(step.data, step.settlement)

        assertSoftly {
            withClue("the data step: ${pushed.second}") { pushed.first shouldBe 200 }
            withClue("the settlement behind it: ${settled.second}") {
                settled.first shouldBe 200
                settled.second["data"] shouldBe pushed.second["data"]
            }
            receiveRow(step.operationId) shouldBe "3|-"
            uatEffects(step.operationId, step.template) shouldBe "audits=2 receipts=2 releases=1"
            pushRawToUat(step.earlier).second["data"] shouldBe step.earlierAnswer
            withClue("the receipt is terminal: the same data step replays it") {
                pushRawToUat(step.data).second["data"] shouldBe pushed.second["data"]
            }
            uatEffects(step.operationId, step.template) shouldBe "audits=2 receipts=2 releases=1"
        }
    }

    private fun assertSettledWithoutResend(
        case: String,
        operationId: String,
        run: PromotionRun,
    ) = assertSoftly {
        withClue(case) {
            run.state shouldBe PromotionRun.STATE_STOPPED
            relay.dataPushes.size shouldBe 1
            relay.settlements.size shouldBe 1
            receiveRow(operationId) shouldBe "1|1"
        }
    }

    private fun publishEndpointOn(
        port: Int,
        path: String,
        pipeline: String,
    ) {
        val created =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(adminSession())
                .body("""{"path": "$path", "method": "GET", "pipeline": "$pipeline", "pipeline_version": 1}""")
                .post("/api/v1/endpoints")
        withClue("publish $path: ${created.asString()}") { created.statusCode shouldBe 201 }
        val id = created.jsonPath().getString("data.id")
        val hash =
            given()
                .port(port)
                .asSession(adminSession())
                .get("/api/v1/endpoints/$id/versions/1")
                .jsonPath()
                .getString("data.body_hash")
        given()
            .port(port)
            .asSession(adminSession())
            .header("If-Match", hash)
            .post("/api/v1/endpoints/$id/release")
            .then()
            .statusCode(200)
    }

    private fun uatAcceptedCount(): Int = uatJdbc.scalar("SELECT COUNT(*) FROM audit_log WHERE event = 'auth.promotion.accepted'").toInt()

    private fun pushRawToUat(body: JsonNode): Pair<Int, JsonNode> = pushTextToUat(mapper.writeValueAsString(body))

    private fun pushTextToUat(body: String): Pair<Int, JsonNode> = postToUat(body).let { it.statusCode() to mapper.readTree(it.body()) }

    private fun postToUat(body: String): HttpResponse<String> {
        val req =
            HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:$portUat/api/v1/promotion/push"))
                .header("Content-Type", "application/json")
                .header("DP-Promotion-Key", SERVER_KEY)
                .timeout(ANSWER_WAIT)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString())
    }

    private fun inventoryLookupOnUat(
        operationId: String,
        stepId: Int,
    ): JsonNode {
        val uri =
            URI.create(
                "http://127.0.0.1:$portUat/api/v1/promotion/inventory?workspace=$WORKSPACE&operation_id=$operationId&step_id=$stepId",
            )
        val req =
            HttpRequest
                .newBuilder(uri)
                .header("DP-Promotion-Key", SERVER_KEY)
                .GET()
                .build()
        val resp = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString())
        resp.statusCode() shouldBe 200
        return mapper.readTree(resp.body())
    }

    private fun templatePushStep(
        id: String,
        sqlBody: String,
        operationId: String = UUID.randomUUID().toString(),
    ): ObjectNode {
        val base = PromotionEnvelopeV1Helper.fromLegacyStepFixture("/promotion-step/template-step.json", operationId = operationId)
        val entry = base["entries"][0] as ObjectNode
        val payload = entry["payload"] as ObjectNode
        payload.put("id", id)
        payload.put("display_name", id)
        payload.put("body", sqlBody)
        val repo = checkNotNull(uat).getBean(Class.forName("co.datapipelines.templates.TemplateRepository"))
        val hashMethod = repo.javaClass.methods.single { it.name == "computeBodyHash" && it.parameterCount == 8 }
        val hash =
            hashMethod.invoke(
                repo,
                payload["engine"].asText(),
                payload["dialect"].asText(),
                payload["is_library"].asBoolean(),
                mapper.writeValueAsString(payload["imports"]),
                sqlBody,
                null,
                null,
                null,
            ) as String
        payload.put("body_hash", hash)
        entry.putArray("identity").add(id)
        entry.put("body_hash", hash)
        return PromotionEnvelopeV1Helper.signStep(base)
    }

    private fun storedTemplateHash(templateId: String): String =
        uatJdbc.scalar(
            "SELECT tv.body_hash FROM template_versions tv JOIN templates t ON t.id = tv.template_id " +
                "WHERE t.name = '$templateId' AND tv.version = 1",
        )

    private fun checkedPipelinePushStep(
        name: String,
        templateId: String,
        templateHash: String = storedTemplateHash(templateId),
    ): ObjectNode {
        val base = PromotionEnvelopeV1Helper.fromLegacyStepFixture("/promotion-step/pipeline-step.json")
        val entry = base["entries"][0] as ObjectNode
        val payload = entry["payload"] as ObjectNode
        val pipeId = UUID.randomUUID().toString()
        payload.put("id", pipeId)
        payload.put("name", name)
        payload.put("display_name", name)
        payload.remove("caller_output")
        val node = payload["nodes"][0] as ObjectNode
        node.put("source", DATASOURCE)
        (node["template"] as ObjectNode).apply {
            put("id", templateId)
            put("version", 1)
            remove("key")
        }
        payload.putArray("checks").addObject().apply {
            put("id", "one_row")
            put("name", "One row expected")
            put("datasource", DATASOURCE)
            put("sql", "SELECT n FROM tx_check_rows")
            putObject("expected").put("kind", "rows").put("rows", 1)
        }
        val bodyOnly = payload.deepCopy()
        listOf("id", "version", "body_hash", "released_at", "caller_output").forEach { bodyOnly.remove(it) }
        val deserializer = Class.forName("co.datapipelines.pipeline.PipelineDeserializer").getConstructor().newInstance()
        val pipeline =
            deserializer.javaClass
                .getMethod(
                    "readOrThrow",
                    String::class.java,
                ).invoke(deserializer, mapper.writeValueAsString(bodyOnly))
        val serializer = Class.forName("co.datapipelines.pipeline.PipelineSerializer").getConstructor().newInstance()
        val canonical =
            serializer.javaClass
                .getMethod(
                    "write",
                    Class.forName("co.datapipelines.pipeline.Pipeline"),
                ).invoke(serializer, pipeline) as String
        val pipeRepo = checkNotNull(uat).getBean(Class.forName("co.datapipelines.pipeline.PipelineRepository"))
        val hash = pipeRepo.javaClass.getMethod("computeBodyHash", String::class.java).invoke(pipeRepo, canonical) as String
        payload.put("body_hash", hash)
        entry.putArray("identity").add(pipeId)
        entry.put("body_hash", hash)
        val pins = entry.putArray("pins")
        pins.add(PromotionEnvelopeV1Helper.buildPin("template", listOf(templateId), 1, templateHash))
        (base["entries"] as com.fasterxml.jackson.databind.node.ArrayNode).remove(1)
        return PromotionEnvelopeV1Helper.signStep(base)
    }

    private fun setUatCheckRows(count: Int) {
        val url = "jdbc:h2:mem:promo_tx_${firstPortUat}_$DATASOURCE;DB_CLOSE_DELAY=-1;MODE=PostgreSQL"
        DriverManager.getConnection(url, "sa", "sa").use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE TABLE IF NOT EXISTS tx_check_rows (n INTEGER)")
                st.execute("DELETE FROM tx_check_rows")
                repeat(count) { st.execute("INSERT INTO tx_check_rows VALUES (1)") }
            }
        }
    }

    private fun devPromotionService(): PromotionService = checkNotNull(dev).getBean(PromotionService::class.java)

    private fun adminSession(): String =
        E2eSession.jwt(SECRET, ADMIN_USER_ID.toString(), "transport-contract@datapipelines.test", WORKSPACE)

    private fun registerDatasourceOn(
        port: Int,
        name: String,
    ) {
        val existing =
            given()
                .port(port)
                .asSession(adminSession())
                .`when`()
                .get("/api/v1/datasources/$name")
        if (existing.statusCode == 200) return
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .body(
                """
                {"name": "$name", "display_name": "Transport Contract", "dialect": "H2",
                 "jdbc_url": "jdbc:h2:mem:promo_tx_${port}_$name;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
                 "username": "sa", "password": "sa"}
                """.trimIndent(),
            ).`when`()
            .post("/api/v1/datasources")
            .then()
            .statusCode(201)
    }

    private fun createAndReleaseTemplateOn(
        port: Int,
        id: String,
        body: String,
    ) {
        val created =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(adminSession())
                .body(
                    """
                    {"id": "$id", "dialect": "H2", "display_name": "Transport $id",
                     "description": "Transport test", "is_library": false,
                     "imports": [], "body": ${mapper.writeValueAsString(body)}}
                    """.trimIndent(),
                ).`when`()
                .post("/api/v1/templates")
                .then()
                .statusCode(201)
                .extract()
        val hash = created.jsonPath().getString("data.body_hash")
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .header("If-Match", hash)
            .body("""{"name": "$id"}""")
            .`when`()
            .post("/api/v1/templates/release")
            .then()
            .statusCode(200)
    }

    private fun createAndReleasePipelineOn(
        port: Int,
        name: String,
        templateId: String,
    ) {
        val body =
            mapper.writeValueAsString(
                mapOf(
                    "schema_version" to 1,
                    "name" to name,
                    "display_name" to name,
                    "description" to "Transport test",
                    "nodes" to
                        listOf(
                            mapOf(
                                "id" to "n1",
                                "description" to "transport contract read",
                                "type" to "DQL",
                                "source" to DATASOURCE,
                                "template" to mapOf("id" to templateId, "version" to 1),
                                "output" to mapOf("target" to "caller"),
                                "depends_on" to emptyList<String>(),
                            ),
                        ),
                ),
            )
        val created =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(adminSession())
                .body(body)
                .`when`()
                .post("/api/v1/pipelines")
                .then()
                .statusCode(201)
                .extract()
        val id = created.jsonPath().getString("data.id")
        val hash = created.jsonPath().getString("data.body_hash")
        given()
            .port(port)
            .asSession(adminSession())
            .header("If-Match", hash)
            .`when`()
            .post("/api/v1/pipelines/$id/release")
            .then()
            .statusCode(200)
    }

    /** One database session that waits for a lock, and the sessions ahead of it. */
    private data class Waiter(
        val pid: Int,
        val blockedBy: List<Int>,
    )

    /**
     * Rebuilds the sender's target client with [CLIENT_WAIT] as its one wait for an answer (`PromotionSenderIntegrationTest`'s
     * `ShortWait`): the wait is a constructor value, not a setting. A context closes the client its factory created, not this
     * one, so [built] keeps each and [stopPair] closes them.
     */
    private object ShortWait : ApplicationContextInitializer<ConfigurableApplicationContext> {
        val built = CopyOnWriteArrayList<PromotionTargetClient>()

        override fun initialize(context: ConfigurableApplicationContext) {
            context.beanFactory.addBeanPostProcessor(
                object : BeanPostProcessor {
                    override fun postProcessAfterInitialization(
                        bean: Any,
                        beanName: String,
                    ): Any {
                        if (bean !is PromotionTargetClient) return bean
                        val properties = context.getBean(PromotionProperties::class.java)
                        return PromotionTargetClient(properties, requestTimeout = CLIENT_WAIT).also { built += it }
                    }
                },
            )
        }
    }

    private class Jdbc(
        private val url: String,
        private val user: String,
        private val password: String,
    ) {
        fun scalar(sql: String): String =
            DriverManager.getConnection(url, user, password).use { conn ->
                conn.createStatement().use { st ->
                    st.executeQuery(sql).use { rs ->
                        check(rs.next()) { "no row for: $sql" }
                        rs.getString(1) ?: ""
                    }
                }
            }

        fun execute(sql: String) {
            DriverManager.getConnection(url, user, password).use { conn ->
                conn.createStatement().use { it.execute(sql) }
            }
        }

        /** Runs [block] while this connection holds [workspace]'s row: every guarded writer of it waits, then is refused busy. */
        fun <T> holdingWorkspaceRow(
            workspace: String,
            block: () -> T,
        ): T =
            DriverManager.getConnection(url, user, password).use { conn ->
                conn.autoCommit = false
                conn.createStatement().use { it.executeQuery("SELECT id FROM workspaces WHERE name = '$workspace' FOR UPDATE").close() }
                try {
                    block()
                } finally {
                    conn.rollback()
                }
            }

        /** The sessions waiting for a `workspaces` row lock now, read on a connection of its own: never a frozen snapshot. */
        fun workspaceWaiters(): List<Waiter> =
            DriverManager.getConnection(url, user, password).use { conn ->
                conn.createStatement().use { st ->
                    st
                        .executeQuery(
                            "SELECT pid, pg_blocking_pids(pid) FROM pg_stat_activity " +
                                "WHERE datname = current_database() AND wait_event_type = 'Lock' AND query LIKE '%workspaces%'",
                        ).use { rs ->
                            buildList {
                                while (rs.next()) {
                                    add(Waiter(rs.getInt(1), (rs.getArray(2).array as Array<*>).map { (it as Number).toInt() }))
                                }
                            }
                        }
                }
            }

        /** Runs [block] while nothing can read [table]: a read of it waits for its own statement bound. */
        fun <T> holdingTable(
            table: String,
            block: () -> T,
        ): T =
            DriverManager.getConnection(url, user, password).use { conn ->
                conn.autoCommit = false
                conn.createStatement().use { it.execute("LOCK TABLE $table IN ACCESS EXCLUSIVE MODE") }
                try {
                    block()
                } finally {
                    conn.rollback()
                }
            }

        fun seedAdmin() {
            execute(
                SharedE2e.withHumanDirectory(
                    """
                    INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin)
                    VALUES ('$ADMIN_USER_ID', 'transport-contract@datapipelines.test', 'Transport Admin', 'test', 'tx-contract-sub', TRUE, TRUE)
                    ON CONFLICT (id) DO NOTHING
                    """.trimIndent(),
                ),
            )
        }
    }

    companion object {
        private const val REDIS_PORT = 6379
        private const val WORKSPACE = "default"
        private const val DATASOURCE = "tx_contract_h2"
        private const val TEMPLATE_ID = "test/tx_contract_leaf.sql"
        private const val PIPELINE_NAME = "test/tx_contract_pipe"

        /** Both servers' `datapipelines.web.max-request-bytes`: not the default, so a test that sees it proves the wiring. */
        private const val REQUEST_CAP = 262_144
        private const val CREATE_OVERHEAD = 400
        private const val DEEP_PAYLOAD = 80
        private const val EXPANDING_NUMBERS = 400

        /** uat's metadata budget: short, so the case that spends it whole ends soon. */
        private const val METADATA_SECONDS = 4

        /** The short sender's one wait for an answer: long enough for a real push here, short enough to spend whole. */
        private val CLIENT_WAIT: Duration = Duration.ofSeconds(4)

        /** A push sent by hand fails its test, rather than hang it, once the receiver has been silent this long. */
        private val ANSWER_WAIT: Duration = Duration.ofSeconds(60)
        private val WAIT_CEILING: Duration = Duration.ofSeconds(30)
        private const val POLL_MILLIS = 20L

        private val UAT_SETTINGS
            get() =
                arrayOf(
                    "--datapipelines.deployment.promotion.server-key=$SERVER_KEY",
                    "--datapipelines.release.dependencies.metadata-timeout-seconds=$METADATA_SECONDS",
                    "--datapipelines.release.dependencies.statement-timeout-seconds=$METADATA_SECONDS",
                )
        private const val SERVER_KEY = "promotion-transport-test-key-not-a-real-secret"
        private val ADMIN_USER_ID: UUID = UUID.fromString("00000000-0000-0000-0000-000000000911")
        private val SECRET: String =
            Base64.getEncoder().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })

        @Container
        @JvmStatic
        val postgresDev: PostgreSQLContainer<*> =
            PostgreSQLContainer("postgres:16-alpine").withDatabaseName("dp_tx_dev").withUsername("dp").withPassword("dp")

        @Container
        @JvmStatic
        val postgresUat: PostgreSQLContainer<*> =
            PostgreSQLContainer("postgres:16-alpine").withDatabaseName("dp_tx_uat").withUsername("dp").withPassword("dp")

        @Container
        @JvmStatic
        val redisDev: GenericContainer<*> = GenericContainer("redis:7-alpine").withExposedPorts(REDIS_PORT)

        @Container
        @JvmStatic
        val redisUat: GenericContainer<*> = GenericContainer("redis:7-alpine").withExposedPorts(REDIS_PORT)

        private var dev: ConfigurableApplicationContext? = null
        private var uat: ConfigurableApplicationContext? = null
        private var portDev: Int = 0
        private var portUat: Int = 0

        /** uat's port when [DATASOURCE] was registered on it: the name of its database, whatever port a restart gives uat. */
        private var firstPortUat: Int = 0
        private lateinit var relay: PromotionFaultRelay
        private lateinit var devJdbc: Jdbc
        private lateinit var uatJdbc: Jdbc

        @BeforeAll
        @JvmStatic
        fun bootPair() {
            uat =
                boot(
                    postgres = postgresUat,
                    redis = redisUat,
                    name = "uat",
                    authoring = false,
                    extra = UAT_SETTINGS,
                )
            portUat = portOf(uat)
            firstPortUat = portUat
            relay = PromotionFaultRelay(portUat)
            startDev()
            devJdbc = Jdbc(postgresDev.jdbcUrl, postgresDev.username, postgresDev.password)
            uatJdbc = Jdbc(postgresUat.jdbcUrl, postgresUat.username, postgresUat.password)
            devJdbc.seedAdmin()
            uatJdbc.seedAdmin()
        }

        private fun startDev(vararg initializers: ApplicationContextInitializer<ConfigurableApplicationContext>) {
            dev =
                boot(
                    postgres = postgresDev,
                    redis = redisDev,
                    name = "dev",
                    authoring = true,
                    extra =
                        arrayOf(
                            "--datapipelines.deployment.promotion.target.base-url=http://127.0.0.1:${relay.port}",
                            "--datapipelines.deployment.promotion.target.server-key=$SERVER_KEY",
                            "--datapipelines.deployment.promotion.inventory-cache-ttl-seconds=0",
                        ),
                    initializers = initializers,
                )
            portDev = portOf(dev)
        }

        private fun restartDev(vararg initializers: ApplicationContextInitializer<ConfigurableApplicationContext>) {
            dev?.close()
            startDev(*initializers)
        }

        private fun restartUat() {
            uat?.close()
            uat =
                boot(
                    postgres = postgresUat,
                    redis = redisUat,
                    name = "uat",
                    authoring = false,
                    extra = UAT_SETTINGS,
                )
            portUat = portOf(uat)
            relay.targetPort = portUat
        }

        @AfterAll
        @JvmStatic
        fun stopPair() {
            dev?.close()
            ShortWait.built.forEach { it.close() }
            if (::relay.isInitialized) relay.close()
            uat?.close()
        }

        private fun boot(
            postgres: PostgreSQLContainer<*>,
            redis: GenericContainer<*>,
            name: String,
            authoring: Boolean,
            extra: Array<String>,
            initializers: Array<out ApplicationContextInitializer<ConfigurableApplicationContext>> = emptyArray(),
        ): ConfigurableApplicationContext =
            SpringApplicationBuilder(DatapipelinesApplication::class.java)
                .initializers(*initializers)
                .run(
                    *
                        arrayOf(
                            "--server.port=0",
                            "--management.server.port=0",
                            "--spring.datasource.url=${postgres.jdbcUrl}",
                            "--spring.datasource.username=${postgres.username}",
                            "--spring.datasource.password=${postgres.password}",
                            "--datapipelines.redis.password=",
                            "--datapipelines.redis.host=${redis.host}",
                            "--datapipelines.redis.port=${redis.getMappedPort(REDIS_PORT)}",
                            "--datapipelines.jwt.secret=$SECRET",
                            "--datapipelines.db.encryption-key=$SECRET",
                            "--datapipelines.auth.local.enabled=true",
                            "--datapipelines.auth.base-url=http://localhost:8080",
                            "--datapipelines.env=$name",
                            "--datapipelines.posture=development",
                            "--datapipelines.web.max-request-bytes=$REQUEST_CAP",
                            "--datapipelines.deployment.authoring-enabled=$authoring",
                        ) + extra,
                )

        private fun portOf(ctx: ConfigurableApplicationContext?): Int =
            Integer.parseInt(checkNotNull(ctx?.environment?.getProperty("local.server.port")))
    }
}
