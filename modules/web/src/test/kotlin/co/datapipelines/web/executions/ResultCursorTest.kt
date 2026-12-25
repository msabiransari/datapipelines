package co.datapipelines.web.executions

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.executor.ExecutionRecord
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionStatus
import co.datapipelines.executor.ExecutionTrigger
import co.datapipelines.executor.ResultConfig
import co.datapipelines.executor.ResultPage
import co.datapipelines.executor.ResultReference
import co.datapipelines.executor.ResultStore
import co.datapipelines.executor.StoredResultView
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.LogicalType
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.metrics.WebMetrics
import co.datapipelines.web.ownedResults
import co.datapipelines.web.sse.ExecutionStreamAuthority
import co.datapipelines.web.sse.StreamVerdict
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.UUID

/**
 * The cursor's §7.6 rule order and its two served formats, over mocked stores.
 */
class ResultCursorTest {
    private val executions = mockk<ExecutionRepository>()
    private val resultStore = mockk<ResultStore>()
    private val cursor =
        ResultCursor(
            executions,
            ownedResults(resultStore),
            ResultConfig(pageSizeRows = 3, pageMaxRows = 10),
            WebMetrics(SimpleMeterRegistry()),
        )

    private val owner = UUID.randomUUID()
    private val executionId = UUID.randomUUID()
    private val workspaceId = UUID.randomUUID()
    private val key = ResultReference.ExecutionSpecific(executionId)

    private fun principal(
        userId: UUID = owner,
        workspaceAdmin: Boolean = false,
    ) = AuthenticatedPrincipal(
        userId,
        "a@b.c",
        "A",
        AuthMethod.API_KEY,
        "dpk_x",
        workspace =
            WorkspaceContext(
                workspaceId,
                "acme",
                // RBAC round 1: "an admin reads any execution" is the capability, not a scope.
                if (workspaceAdmin) WorkspaceRole.WORKSPACE_ADMIN else WorkspaceRole.VIEWER,
            ),
    )

    private fun record(
        status: ExecutionStatus,
        executedBy: UUID = owner,
        rows: Long? = 5,
        resultUnavailable: Boolean = false,
    ) = ExecutionRecord(
        executionId = executionId,
        pipelineId = UUID.randomUUID(),
        pipelineVersion = 1,
        status = status,
        parametersJson = "{}",
        executedBy = executedBy,
        triggeredVia = ExecutionTrigger.REST,
        resultRowCount = rows,
        resultUnavailable = resultUnavailable,
    )

    /**
     * #10 L2: a dashboard run streams into the refresh's collector and stores nothing, so its cursor would answer an
     * empty page that reads as a successful zero-row result. It is the same 404 as an unknown execution — for its own
     * owner too, whose run it is.
     */
    @Test
    fun `a dashboard-triggered run has no result - the same 404 for its owner, whatever its status`() {
        listOf(ExecutionStatus.SUCCESS, ExecutionStatus.RUNNING, ExecutionStatus.FAILED).forEach { status ->
            every { executions.findById(any(), executionId) } returns
                record(status).copy(triggeredVia = ExecutionTrigger.DASHBOARD, resultRowCount = null)

            shouldThrow<ApiException> { cursor.readable(executionId, principal()) }.code shouldBe "result.execution_not_found"
        }
    }

    @Test
    fun `an unknown or non-owned execution is the same 404`() {
        every { executions.findById(any(), executionId) } returns null
        shouldThrow<ApiException> { cursor.readable(executionId, principal()) }.code shouldBe "result.execution_not_found"

        every { executions.findById(any(), executionId) } returns record(ExecutionStatus.SUCCESS, executedBy = UUID.randomUUID())
        shouldThrow<ApiException> { cursor.readable(executionId, principal()) }.code shouldBe "result.execution_not_found"
    }

    @Test
    fun `admin reads any execution`() {
        every { executions.findById(any(), executionId) } returns record(ExecutionStatus.SUCCESS, executedBy = UUID.randomUUID())
        cursor.readable(executionId, principal(userId = UUID.randomUUID(), workspaceAdmin = true)).record.status shouldBe
            ExecutionStatus.SUCCESS
    }

    @Test
    fun `running is 409-incomplete and failed is 410-failed`() {
        every { executions.findById(any(), executionId) } returns record(ExecutionStatus.RUNNING)
        shouldThrow<ApiException> { cursor.readable(executionId, principal()) }.code shouldBe "result.execution_incomplete"

        every { executions.findById(any(), executionId) } returns record(ExecutionStatus.FAILED)
        shouldThrow<ApiException> { cursor.readable(executionId, principal()) }.code shouldBe "result.execution_failed"

        every { executions.findById(any(), executionId) } returns record(ExecutionStatus.ABORTED)
        shouldThrow<ApiException> { cursor.readable(executionId, principal()) }.code shouldBe "result.execution_failed"
    }

    /**
     * #1035: an OUTCOME_UNKNOWN run may or may not have committed, and its result was never exposed. The cursor
     * says so by status — never the "failed" wording of a rollback — and carries the status in the details.
     */
    @Test
    fun `an outcome-unknown execution is 410-failed with its status in the details, never a page`() {
        every { executions.findById(any(), executionId) } returns record(ExecutionStatus.OUTCOME_UNKNOWN)

        val refused = shouldThrow<ApiException> { cursor.readable(executionId, principal()) }

        refused.code shouldBe "result.execution_failed"
        refused.details["status"] shouldBe "OUTCOME_UNKNOWN"
    }

    /** #1035: the commit is confirmed (SUCCESS) but the result was never delivered — a storage failure, not a 404. */
    @Test
    fun `a successful execution whose result was never delivered is 503 storage-unavailable with the delivery reason`() {
        every { executions.findById(any(), executionId) } returns record(ExecutionStatus.SUCCESS, resultUnavailable = true)

        val refused = shouldThrow<ApiException> { cursor.readable(executionId, principal()) }

        refused.code shouldBe "result.storage_unavailable"
        refused.details["reason"] shouldBe "result_delivery_failed"
    }

    @Test
    fun `a successful zero-caller execution yields the empty page, not an error`() {
        every { executions.findById(any(), executionId) } returns record(ExecutionStatus.SUCCESS, rows = null)
        val page = cursor.jsonPage(cursor.readable(executionId, principal()), 0L, null)
        page["total_rows"] shouldBe 0L
        page["has_more"] shouldBe false
    }

    @Test
    fun `an expired result is 410 expired`() {
        every { executions.findById(any(), executionId) } returns record(ExecutionStatus.SUCCESS)
        every { resultStore.page(key, 0L, 3) } returns null
        shouldThrow<ApiException> { cursor.jsonPage(cursor.readable(executionId, principal()), 0L, null) }
            .code shouldBe "result.expired"
    }

    @Test
    fun `json page shape matches section 7-3`() {
        val expires = Instant.parse("2026-08-05T14:35:02Z")
        val schema = listOf(ColumnSchema("customer_id", LogicalType.INTEGER))
        every { executions.findById(any(), executionId) } returns record(ExecutionStatus.SUCCESS)
        every { resultStore.page(key, 0L, 3) } returns
            ResultPage(schema, listOf(listOf(1), listOf(2)), 0L, 3, 5, expires)

        val page = cursor.jsonPage(cursor.readable(executionId, principal()), 0L, null)
        page["row_count"] shouldBe 2
        page["total_rows"] shouldBe 5L
        page["has_more"] shouldBe true
        page["expires_at"] shouldBe "2026-08-05T14:35:02Z"
    }

    @Test
    fun `csv carries a header row and wire-string values, fully paged`() {
        val expires = Instant.parse("2026-08-05T14:35:02Z")
        val schema =
            listOf(
                ColumnSchema("customer_id", LogicalType.INTEGER),
                ColumnSchema("total", LogicalType.BIGDECIMAL, 18, 2),
                ColumnSchema("note", LogicalType.STRING),
            )
        val pagedCursor =
            ResultCursor(
                executions,
                ownedResults(resultStore),
                ResultConfig(pageSizeRows = 2, pageMaxRows = 2),
                WebMetrics(SimpleMeterRegistry()),
            )
        every { executions.findById(any(), executionId) } returns record(ExecutionStatus.SUCCESS)
        every { resultStore.verifyComplete(key, null) } returns StoredResultView(key, schema, emptyList(), 3, 100, expires)
        every { resultStore.page(key, 0L, 2) } returns
            ResultPage(schema, listOf(listOf(1, "12345.67", "a,b"), listOf(2, "9.10", null)), 0L, 2, 3, expires)
        every { resultStore.page(key, 2L, 2) } returns
            ResultPage(schema, listOf(listOf(3, "1.00", "say \"hi\"")), 2L, 2, 3, expires)

        val out = ByteArrayOutputStream()
        pagedCursor.openCsv(pagedCursor.readable(executionId, principal())).writeTo(out)

        out.toString(Charsets.UTF_8) shouldBe
            "customer_id,total,note\n1,12345.67,\"a,b\"\n2,9.10,\n3,1.00,\"say \"\"hi\"\"\"\n"
    }

    @Test
    fun `a download whose last row is missing is refused before anything is written`() {
        every { executions.findById(any(), executionId) } returns record(ExecutionStatus.SUCCESS)
        every { resultStore.verifyComplete(key, null) } returns null

        shouldThrow<ApiException> { cursor.openCsv(cursor.readable(executionId, principal())) }.code shouldBe "result.expired"
    }

    @Test
    fun `csv formula injection - STRING cells starting with formula characters are quote-prefixed`() {
        val expires = Instant.parse("2026-08-05T14:35:02Z")
        val schema =
            listOf(
                ColumnSchema("label", LogicalType.STRING),
                ColumnSchema("amount", LogicalType.BIGDECIMAL, 18, 2),
            )
        every { executions.findById(any(), executionId) } returns record(ExecutionStatus.SUCCESS)
        every { resultStore.verifyComplete(key, null) } returns StoredResultView(key, schema, emptyList(), 4, 100, expires)
        every { resultStore.page(key, 0L, 10) } returns
            ResultPage(
                schema,
                listOf(
                    listOf("=HYPERLINK(\"http://evil\")", "9.10"),
                    listOf("+cmd", "-3.25"), // a negative BIGDECIMAL wire-string stays verbatim
                    listOf("@mention", null),
                    listOf("\tlead", "0.00"),
                ),
                0L,
                10,
                4,
                expires,
            )

        val out = ByteArrayOutputStream()
        cursor.openCsv(cursor.readable(executionId, principal())).writeTo(out)

        val expected =
            buildString {
                append("label,amount\n")
                append("\"'=HYPERLINK(\"\"http://evil\"\")\",9.10\n")
                append("'+cmd,-3.25\n")
                append("'@mention,\n")
                append("'\tlead,0.00\n")
            }
        out.toString(Charsets.UTF_8) shouldBe expected
    }

    @Test
    fun `unknown formats and the unserved arrow format are format_unsupported`() {
        shouldThrow<ApiException> { cursor.formatOf("yaml") }.code shouldBe "result.format_unsupported"
        shouldThrow<ApiException> { cursor.formatOf("arrow") }.code shouldBe "result.format_unsupported"
        cursor.formatOf(null) shouldBe "json"
        cursor.formatOf("CSV") shouldBe "csv"
    }

    // ---------------------------------------------------------------- #1338 r7 V1: the download's session, judged per page

    private val expires = Instant.parse("2026-08-05T14:35:02Z")
    private val pagedSchema = listOf(ColumnSchema("n", LogicalType.INTEGER))

    /** A provider session: the one the session route admitted and hands to the download. */
    private val session =
        AuthenticatedPrincipal(
            owner,
            "a@b.c",
            "A",
            AuthMethod.OIDC,
            workspace = WorkspaceContext(workspaceId, "acme", WorkspaceRole.VIEWER),
        )

    /** An authority double answering [answers] in order, one per judgement; it records every judgement it was asked. */
    private class ScriptedAuthority(
        vararg answers: StreamVerdict,
    ) {
        private val queue = ArrayDeque(answers.toList())
        val asked = mutableListOf<UUID>()
        val authority =
            mockk<ExecutionStreamAuthority> {
                every { verdict(any(), any()) } answers {
                    asked += secondArg<UUID>()
                    queue.removeFirst()
                }
            }
    }

    /** Five rows in pages of two: offsets 0, 2 and 4. Every page is stubbed, so a read the guard should prevent is visible. */
    private fun threePageCursor(authority: ExecutionStreamAuthority?): ResultCursor {
        every { executions.findById(any(), executionId) } returns record(ExecutionStatus.SUCCESS)
        every { resultStore.verifyComplete(key, null) } returns StoredResultView(key, pagedSchema, emptyList(), 5, 100, expires)
        every { resultStore.page(key, 0L, 2) } returns ResultPage(pagedSchema, listOf(listOf(1), listOf(2)), 0L, 2, 5, expires)
        every { resultStore.page(key, 2L, 2) } returns ResultPage(pagedSchema, listOf(listOf(3), listOf(4)), 2L, 2, 5, expires)
        every { resultStore.page(key, 4L, 2) } returns ResultPage(pagedSchema, listOf(listOf(5)), 4L, 2, 5, expires)
        return ResultCursor(
            executions,
            ownedResults(resultStore),
            ResultConfig(pageSizeRows = 2, pageMaxRows = 2),
            WebMetrics(SimpleMeterRegistry()),
            sessionAuthority = authority,
        )
    }

    private fun ResultCursor.sessionDownload(): CsvDownload = openCsv(readable(executionId, session).copy(session = session))

    @Test
    fun `a session refused before the second page stops the download with page one only and reads no later page`() {
        listOf(StreamVerdict.REVOKED, StreamVerdict.EXPIRED).forEach { refusal ->
            val judge = ScriptedAuthority(refusal)
            val cursor = threePageCursor(judge.authority)
            val out = ByteArrayOutputStream()

            shouldThrow<DownloadSessionRefusedException> { cursor.sessionDownload().writeTo(out) }

            out.toString(Charsets.UTF_8) shouldBe "n\n1\n2\n"
            verify(exactly = 0) { resultStore.page(key, 2L, any()) }
            verify(exactly = 0) { resultStore.page(key, 4L, any()) }
            judge.asked shouldBe listOf(executionId)
        }
    }

    @Test
    fun `a session allowed before the second page and refused before the third writes two pages and never reads the third`() {
        val judge = ScriptedAuthority(StreamVerdict.ALLOWED, StreamVerdict.REVOKED)
        val cursor = threePageCursor(judge.authority)
        val out = ByteArrayOutputStream()

        shouldThrow<DownloadSessionRefusedException> { cursor.sessionDownload().writeTo(out) }

        out.toString(Charsets.UTF_8) shouldBe "n\n1\n2\n3\n4\n"
        verify(exactly = 0) { resultStore.page(key, 4L, any()) }
        judge.asked shouldBe listOf(executionId, executionId)
    }

    @Test
    fun `a session allowed throughout downloads every page, judged once before each page after the first`() {
        val judge = ScriptedAuthority(StreamVerdict.ALLOWED, StreamVerdict.ALLOWED)
        val out = ByteArrayOutputStream()

        threePageCursor(judge.authority).sessionDownload().writeTo(out)

        out.toString(Charsets.UTF_8) shouldBe "n\n1\n2\n3\n4\n5\n"
        judge.asked shouldBe listOf(executionId, executionId)
    }

    @Test
    fun `a session download with no authority to ask is refused before the second page (fail closed)`() {
        val out = ByteArrayOutputStream()

        shouldThrow<DownloadSessionRefusedException> { threePageCursor(authority = null).sessionDownload().writeTo(out) }

        out.toString(Charsets.UTF_8) shouldBe "n\n1\n2\n"
        verify(exactly = 0) { resultStore.page(key, 2L, any()) }
    }

    @Test
    fun `a download that carries no session never asks the authority and writes the same bytes`() {
        val judge = ScriptedAuthority()
        val cursor = threePageCursor(judge.authority)
        val out = ByteArrayOutputStream()

        cursor.openCsv(cursor.readable(executionId, principal())).writeTo(out)

        out.toString(Charsets.UTF_8) shouldBe "n\n1\n2\n3\n4\n5\n"
        judge.asked shouldBe emptyList()
    }

    @Test
    fun `a zero-caller result and a single-page result ask nothing and are unchanged`() {
        val judge = ScriptedAuthority()
        val cursor = threePageCursor(judge.authority)
        every { executions.findById(any(), executionId) } returns record(ExecutionStatus.SUCCESS, rows = null)
        val empty = ByteArrayOutputStream()
        cursor.sessionDownload().writeTo(empty)
        empty.size() shouldBe 0

        every { executions.findById(any(), executionId) } returns record(ExecutionStatus.SUCCESS, rows = 2)
        every { resultStore.verifyComplete(key, null) } returns StoredResultView(key, pagedSchema, emptyList(), 2, 100, expires)
        every { resultStore.page(key, 0L, 2) } returns ResultPage(pagedSchema, listOf(listOf(1), listOf(2)), 0L, 2, 2, expires)
        val single = ByteArrayOutputStream()
        cursor.sessionDownload().writeTo(single)
        single.toString(Charsets.UTF_8) shouldBe "n\n1\n2\n"

        judge.asked shouldBe emptyList()
    }
}
