package co.datapipelines.application.semantics

import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.semantics.FactRef
import co.datapipelines.datasources.semantics.LearnedFact
import co.datapipelines.datasources.semantics.LearnedFactRecorder
import co.datapipelines.datasources.semantics.LearnedFactRepository
import co.datapipelines.datasources.semantics.LearnedFactScope
import co.datapipelines.datasources.semantics.LearnedFactTrust
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import java.time.Instant
import java.util.UUID

/**
 * [SemanticsService] — the rules ABOVE the recorder: provenance stamping, the D-S9 predicate on
 * outbound links, the §7.1 retire rule, and the audit rows the §9 acceptance counts. The
 * recorder and repository are mocked (their own suites prove them against real databases); the
 * audit sink is a REAL in-memory one, because "an event was emitted" is the contract and a
 * strict mock would pass exactly when the emission is missing.
 */
class SemanticsServiceTest {
    /** The template lens every pre-7e case reads through — no lens narrows a fact listing it does not test. */
    private val everything: co.datapipelines.pipeline.ReadLens = co.datapipelines.pipeline.ReadLens.Everything

    private val repository = mockk<LearnedFactRepository>()
    private val recorder = mockk<LearnedFactRecorder>()
    private val pipelines = mockk<PipelineRepository>()
    private val audit = RecordingAuditSink()
    private val datasources = mockk<DatasourceRegistry>()
    private val service = SemanticsService(repository, recorder, pipelines, audit, datasources)

    @Test
    fun `record stamps who, through what door and in which workspace, then audits the fact - kind, scope, refs, never the text`() {
        val request = slot<LearnedFactRecorder.Request>()
        val stored = SemanticsFixtures.fact()
        every { recorder.record(SemanticsFixtures.warehouse, capture(request)) } returns stored

        val result = service.record(SemanticsFixtures.principal(), SemanticsFixtures.warehouse, command(), WriteSurface.MCP)

        val row = audit.rows.single()
        assertAll(
            { request.captured.recordedBy shouldBe SemanticsFixtures.USER },
            { request.captured.recordedVia shouldBe "mcp" },
            { request.captured.recordedIn shouldBe SemanticsFixtures.ACME },
            { row.event shouldBe SemanticsAuditEvents.RECORDED },
            { row.keyId shouldBe "dpk_ABCDEFGHIJKL" },
            { row.details["kind"] shouldBe "unit" },
            { row.details["scope"] shouldBe "DATASOURCE" },
            { row.details["datasource"] shouldBe "warehouse" },
            { row.details["refs"] shouldBe listOf("orders.amount") },
            { row.details["trust"] shouldBe "observed" },
            { row.details["evidence"] shouldBe true },
            // Redaction: the fact text and the SQL are for the row, not the audit trail.
            { row.details.values.none { it.toString().contains("cents") || it.toString().contains("SELECT") } shouldBe true },
            { result["id"] shouldBe stored.id.toString() },
            { result["from_this_workspace"] shouldBe true },
            { result["evidence_sql"] shouldBe "SELECT amount FROM orders LIMIT 5" },
        )
    }

    @Test
    fun `supersedes and source_pipeline_id must be visible to the caller's workspace - else the not-found answer`() {
        val hidden = UUID.randomUUID()
        every { repository.findVisible(hidden, SemanticsFixtures.ACME) } returns null
        every { pipelines.findById(SemanticsFixtures.ACME, SemanticsFixtures.PIPELINE) } returns null

        val badPredecessor =
            shouldThrow<DatapipelinesException> {
                service.record(SemanticsFixtures.principal(), SemanticsFixtures.warehouse, command(supersedes = hidden), WriteSurface.MCP)
            }
        val badPipeline =
            shouldThrow<DatapipelinesException> {
                service.record(
                    SemanticsFixtures.principal(),
                    SemanticsFixtures.warehouse,
                    command(sourcePipelineId = SemanticsFixtures.PIPELINE),
                    WriteSurface.MCP,
                )
            }
        assertAll(
            { badPredecessor.code shouldBe PipelineErrorCodes.Semantics.NOT_FOUND },
            { badPredecessor.details["field"] shouldBe "supersedes" },
            { badPipeline.code shouldBe PipelineErrorCodes.Execution.NOT_FOUND },
            { audit.rows shouldBe emptyList() },
        )
        verify(exactly = 0) { recorder.record(any(), any()) }
    }

    @Test
    fun `a visible predecessor on another datasource is not-found too - it cannot be superseded from here`() {
        val other = SemanticsFixtures.fact().copy(datasourceName = "other-db")
        every { repository.findVisible(other.id, SemanticsFixtures.ACME) } returns other

        shouldThrow<DatapipelinesException> {
            service.record(SemanticsFixtures.principal(), SemanticsFixtures.warehouse, command(supersedes = other.id), WriteSurface.MCP)
        }.code shouldBe PipelineErrorCodes.Semantics.NOT_FOUND
    }

    @Test
    fun `list applies the scope and table filters over the visible set and renders the full row`() {
        val onOrders = SemanticsFixtures.fact()
        val onEvents =
            SemanticsFixtures.fact(
                refs = listOf(FactRef(null, "events", null)),
                scope = LearnedFactScope.WORKSPACE,
                kind = co.datapipelines.datasources.semantics.LearnedFactKind.DEFINITION,
            )
        every { repository.findVisibleByDatasource("warehouse", SemanticsFixtures.ACME, includeRetired = true, since = null) } returns
            listOf(onOrders, onEvents)

        val all =
            service.list(
                SemanticsFixtures.principal(),
                SemanticsFixtures.warehouse,
                SemanticsService.ListQuery(includeRetired = true),
                everything,
            )
        val orders =
            service.list(
                SemanticsFixtures.principal(),
                SemanticsFixtures.warehouse,
                SemanticsService.ListQuery(table = "orders", includeRetired = true),
                everything,
            )
        val workspace =
            service.list(
                SemanticsFixtures.principal(),
                SemanticsFixtures.warehouse,
                SemanticsService.ListQuery(scope = LearnedFactScope.WORKSPACE, includeRetired = true),
                everything,
            )

        assertAll(
            { all.map { it["id"] } shouldContainExactly listOf(onOrders.id.toString(), onEvents.id.toString()) },
            { orders.map { it["id"] } shouldContainExactly listOf(onOrders.id.toString()) },
            { workspace.map { it["id"] } shouldContainExactly listOf(onEvents.id.toString()) },
            { all.first().containsKey("refs") shouldBe true },
            { all.first().containsKey("source_pipeline") shouldBe false },
        )
    }

    @Test
    fun `list passes since through to the store - the what-was-recorded-since question`() {
        val since = Instant.parse("2026-09-11T00:00:00Z")
        every { repository.findVisibleByDatasource("warehouse", SemanticsFixtures.ACME, includeRetired = false, since = since) } returns
            emptyList()

        service.list(
            SemanticsFixtures.principal(),
            SemanticsFixtures.warehouse,
            SemanticsService.ListQuery(since = since),
            everything,
        ) shouldBe
            emptyList()
    }

    @Test
    fun `retire audits the retirement, and a DATASOURCE fact recorded from another workspace needs ws_admin`() {
        val theirs = SemanticsFixtures.fact(recordedIn = SemanticsFixtures.GLOBEX)
        every { datasources.getVisible("warehouse", SemanticsFixtures.ACME) } returns SemanticsFixtures.warehouse
        every { datasources.getVisibleLive("warehouse", SemanticsFixtures.ACME) } returns SemanticsFixtures.warehouse
        every { repository.findVisible(theirs.id, SemanticsFixtures.ACME) } returns theirs andThen
            theirs.copy(trust = LearnedFactTrust.RETIRED, retiredAt = Instant.now(), retiredReason = "wrong")
        every { repository.retire(theirs.id, "wrong") } returns true

        val refused =
            shouldThrow<DatapipelinesException> { service.retire(SemanticsFixtures.principal(), theirs.id, "wrong") }
        val result = service.retire(SemanticsFixtures.principal(role = WorkspaceRole.WORKSPACE_ADMIN), theirs.id, "wrong")

        assertAll(
            { refused.code shouldBe AuthErrorCodes.ROLE_REQUIRED },
            // #215 (owner ruling 2026-09-24): the cross-workspace retire asks `datasource.manage`,
            // the workspace admin's — not `semantic.retire`, which the author holds too.
            { refused.details["required"] shouldBe "datasource.manage" },
            { refused.details["held"] shouldBe "author" },
            { result["trust"] shouldBe "retired" },
            { audit.rows.map { it.event } shouldContainExactly listOf(SemanticsAuditEvents.RETIRED) },
            { audit.rows.single().details["recorded_in_this_workspace"] shouldBe false },
            { audit.rows.single().details["reason"] shouldBe "wrong" },
        )
    }

    @Test
    fun `retire of an invisible fact is not-found, and a WORKSPACE fact of one's own workspace needs only author`() {
        val gone = UUID.randomUUID()
        every { datasources.getVisible("warehouse", SemanticsFixtures.ACME) } returns SemanticsFixtures.warehouse
        every { datasources.getVisibleLive("warehouse", SemanticsFixtures.ACME) } returns SemanticsFixtures.warehouse
        every { repository.findVisible(gone, SemanticsFixtures.ACME) } returns null
        val mine =
            SemanticsFixtures.fact(
                scope = LearnedFactScope.WORKSPACE,
                kind = co.datapipelines.datasources.semantics.LearnedFactKind.DEFINITION,
            )
        every { repository.findVisible(mine.id, SemanticsFixtures.ACME) } returns mine
        every { repository.retire(mine.id, "obsolete") } returns true

        shouldThrow<DatapipelinesException> { service.retire(SemanticsFixtures.principal(), gone, "x") }.code shouldBe
            PipelineErrorCodes.Semantics.NOT_FOUND
        service.retire(SemanticsFixtures.principal(), mine.id, "obsolete")["id"] shouldBe mine.id.toString()
    }

    // D-S1: a DATASOURCE fact is visible where its datasource is. Retiring one on a datasource the
    // caller's workspace cannot see answers exactly what an id that exists nowhere answers — before
    // the cross-workspace role rule, for every role — and retires nothing, audits nothing. The
    // question is asked as of the call: the registry's live read decides, whatever the cached read
    // last answered.

    @Test
    fun `retire of a DATASOURCE fact recorded elsewhere, on a datasource not visible here, is the absent-id answer for an admin`() {
        retireIsTheAbsentIdAnswer(
            SemanticsFixtures.fact(scope = LearnedFactScope.DATASOURCE, recordedIn = SemanticsFixtures.GLOBEX),
            WorkspaceRole.WORKSPACE_ADMIN,
            cached = null,
        )
    }

    @Test
    fun `retire of a DATASOURCE fact recorded elsewhere, on a datasource not visible here, is the absent-id answer for an author too`() {
        retireIsTheAbsentIdAnswer(
            SemanticsFixtures.fact(scope = LearnedFactScope.DATASOURCE, recordedIn = SemanticsFixtures.GLOBEX),
            WorkspaceRole.AUTHOR,
            cached = null,
        )
    }

    @Test
    fun `retire of a DATASOURCE fact recorded here, on a datasource no longer visible here, is the absent-id answer`() {
        retireIsTheAbsentIdAnswer(
            SemanticsFixtures.fact(scope = LearnedFactScope.DATASOURCE, recordedIn = SemanticsFixtures.ACME),
            WorkspaceRole.AUTHOR,
            cached = null,
        )
    }

    @Test
    fun `retire of a DATASOURCE fact recorded here is the absent-id answer when the live read says not visible, whatever the cache says`() {
        retireIsTheAbsentIdAnswer(
            SemanticsFixtures.fact(scope = LearnedFactScope.DATASOURCE, recordedIn = SemanticsFixtures.ACME),
            WorkspaceRole.AUTHOR,
            cached = SemanticsFixtures.warehouse,
        )
    }

    @Test
    fun `retire of a DATASOURCE fact recorded elsewhere is the absent-id answer for an admin when the live read says not visible`() {
        retireIsTheAbsentIdAnswer(
            SemanticsFixtures.fact(scope = LearnedFactScope.DATASOURCE, recordedIn = SemanticsFixtures.GLOBEX),
            WorkspaceRole.WORKSPACE_ADMIN,
            cached = SemanticsFixtures.warehouse,
        )
    }

    @Test
    fun `retire of a WORKSPACE fact of one's own workspace needs only author, whether or not its datasource is visible`() {
        val mine =
            SemanticsFixtures.fact(
                scope = LearnedFactScope.WORKSPACE,
                kind = co.datapipelines.datasources.semantics.LearnedFactKind.DEFINITION,
                recordedIn = SemanticsFixtures.ACME,
            )
        every { datasources.getVisible("warehouse", SemanticsFixtures.ACME) } returns null
        every { datasources.getVisibleLive("warehouse", SemanticsFixtures.ACME) } returns null
        every { repository.findVisible(mine.id, SemanticsFixtures.ACME) } returns mine andThen
            mine.copy(trust = LearnedFactTrust.RETIRED, retiredAt = Instant.now(), retiredReason = "obsolete")
        every { repository.retire(mine.id, "obsolete") } returns true

        val result = service.retire(SemanticsFixtures.principal(role = WorkspaceRole.AUTHOR), mine.id, "obsolete")

        assertAll(
            { result["id"] shouldBe mine.id.toString() },
            { result["trust"] shouldBe "retired" },
            { audit.rows.map { it.event } shouldContainExactly listOf(SemanticsAuditEvents.RETIRED) },
            { audit.rows.single().details["fact_id"] shouldBe mine.id.toString() },
        )
        verify(exactly = 1) { repository.retire(mine.id, "obsolete") }
    }

    /**
     * [fact] lives on `warehouse`, which the registry's live read answers as not visible to ACME,
     * while its cached read answers [cached]; [role] of ACME retires it. Every path a wrong
     * implementation would take is stubbed (both reads, the retire, the read-back), so a missing,
     * misplaced or stale check fails on one of the three assertions below and never on a missing
     * stub. The three are collected, not short-circuited.
     */
    private fun retireIsTheAbsentIdAnswer(
        fact: LearnedFact,
        role: WorkspaceRole,
        cached: Datasource?,
    ) {
        val expected = absentIdAnswerEchoing(fact.id)
        every { datasources.getVisible("warehouse", SemanticsFixtures.ACME) } returns cached
        every { datasources.getVisibleLive("warehouse", SemanticsFixtures.ACME) } returns null
        every { repository.findVisible(fact.id, SemanticsFixtures.ACME) } returns fact andThen
            fact.copy(trust = LearnedFactTrust.RETIRED, retiredAt = Instant.now(), retiredReason = "wrong")
        every { repository.retire(fact.id, any()) } returns true

        val thrown = runCatching { service.retire(SemanticsFixtures.principal(role = role), fact.id, "wrong") }.exceptionOrNull()

        assertAll(
            { wholeAnswer(thrown) shouldBe expected },
            { verify(exactly = 0) { repository.retire(any(), any()) } },
            { audit.rows shouldBe emptyList() },
        )
    }

    /**
     * The whole error an id that exists nowhere gets from `retire` — class, code, message, every
     * details key and value, cause — with that id replaced by [id] in the two places it is echoed
     * (the message and `details.fact_id`). The control comes first: it must BE the not-found that
     * echoes its own id, or identical refusals of another kind would compare equal.
     */
    private fun absentIdAnswerEchoing(id: UUID): Map<String, Any?> {
        val absent = UUID.randomUUID()
        every { repository.findVisible(absent, SemanticsFixtures.ACME) } returns null
        val control = shouldThrow<DatapipelinesException> { service.retire(SemanticsFixtures.principal(), absent, "x") }
        assertAll(
            { control.code shouldBe PipelineErrorCodes.Semantics.NOT_FOUND },
            { control.message.orEmpty().contains(absent.toString()) shouldBe true },
            { control.details["fact_id"] shouldBe absent.toString() },
        )
        return wholeAnswer(control).let { whole ->
            @Suppress("UNCHECKED_CAST")
            val details = whole["details"] as Map<String, Any?>
            whole +
                mapOf(
                    "message" to (whole["message"] as String).replace(absent.toString(), id.toString()),
                    "details" to details + ("fact_id" to id.toString()),
                )
        }
    }

    private fun wholeAnswer(thrown: Throwable?): Map<String, Any?> =
        mapOf(
            "class" to thrown?.javaClass,
            "code" to (thrown as? DatapipelinesException)?.code,
            "message" to thrown?.message,
            "details" to (thrown as? DatapipelinesException)?.details,
            "cause" to thrown?.cause,
        )

    @Test
    fun `the pipeline link renders only where the reader can read the pipeline - D-S9`() {
        val linked = SemanticsFixtures.fact(sourcePipelineId = SemanticsFixtures.PIPELINE)
        every { repository.findVisibleByDatasource("warehouse", any(), includeRetired = false, since = null) } returns listOf(linked)
        every { pipelines.findById(SemanticsFixtures.ACME, SemanticsFixtures.PIPELINE) } returns pipelineRecord()
        every { pipelines.findById(SemanticsFixtures.GLOBEX, SemanticsFixtures.PIPELINE) } returns null

        val acme =
            service
                .list(
                    SemanticsFixtures.principal(),
                    SemanticsFixtures.warehouse,
                    SemanticsService.ListQuery(),
                    everything,
                ).single()
        val globex =
            service
                .list(
                    SemanticsFixtures.principal(workspaceId = SemanticsFixtures.GLOBEX),
                    SemanticsFixtures.warehouse,
                    SemanticsService.ListQuery(),
                    everything,
                ).single()

        assertAll(
            { acme["source_pipeline"] shouldBe mapOf("id" to SemanticsFixtures.PIPELINE.toString(), "name" to "finance/revenue") },
            { acme["from_this_workspace"] shouldBe true },
            { globex.containsKey("source_pipeline") shouldBe false },
            { globex["from_this_workspace"] shouldBe false },
            // The evidence and trust cross the boundary; only the link stops.
            { globex["evidence_summary"] shouldBe "amount=1250 | amount=300" },
        )
    }

    private fun command(
        supersedes: UUID? = null,
        sourcePipelineId: UUID? = null,
    ) = SemanticsService.RecordCommand(
        scope = LearnedFactScope.DATASOURCE,
        kind = "unit",
        fact = "amount is in cents",
        refs = listOf(FactRef(null, "orders", "amount")),
        evidenceSql = "SELECT amount FROM orders LIMIT 5",
        evidenceSummary = null,
        sourcePipelineId = sourcePipelineId,
        sourceVersion = null,
        supersedes = supersedes,
    )

    private fun pipelineRecord() =
        PipelineRecord(
            id = SemanticsFixtures.PIPELINE,
            name = "finance/revenue",
            displayName = "Revenue",
            description = "",
            ownerId = SemanticsFixtures.USER,
            currentVersion = 1,
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
        )
}
