package co.datapipelines.executor

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.dao.QueryTimeoutException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** #1288 A.4 — locate, authorize, expiry, read: in that order, for every reader. */
class ExecutionResultsTest {
    private val now = Instant.parse("2026-12-15T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val store = mockk<ResultStore>()
    private val bindings = mockk<ResultBindings>()
    private val policy = GrantingPolicy()
    private val workspace = UUID.randomUUID()
    private val caller = UUID.randomUUID()
    private val executionId = UUID.randomUUID()
    private val fill = ResultReference.Reusable(ResultDigest("0f".repeat(32)), UUID.randomUUID())
    private val reader = ResultReader(caller, workspace, ResultReader.REST)
    private val origin = ResultRouteClaim("/orders/1", "GET", "endpoint:1")
    private val endpointReader = reader.copy(channel = ResultReader.ENDPOINT, route = origin)

    /** What the primary says about the content, asked around every read. */
    private var authority: () -> FillAuthority = { FillAuthority.SERVABLE }
    private val results = results()

    private fun results(config: ResultConfig = ResultConfig()) =
        ExecutionResults(store, bindings, ResultRetentionPolicy(config, clock), policy, clock = clock, fills = { authority() })

    @Test
    fun `a bound execution is read by its binding and a legacy one by its own id`() {
        val page = page()
        bound(fill)
        every { store.page(fill, 50, 50) } returns page
        results.page(executionId, reader, 50, 50) shouldBe page

        val own = ResultReference.ExecutionSpecific(executionId)
        every { bindings.locate(executionId) } returns ResultLocation.Legacy(own)
        every { store.page(own, 0, 10) } returns null
        results.page(executionId, reader, 0, 10).shouldBeNull()
    }

    @Test
    fun `a denial comes before the expiry and before the store, and reads as not found`() {
        val denials =
            mapOf<String, () -> ResultReader>(
                "another workspace" to { reader.copy(workspaceId = UUID.randomUUID()) },
                "another route" to { endpointReader.copy(route = origin.copy(normalizedRoute = "/orders/2")) },
                "the sharing policy" to {
                    policy.decision = ResultAccessDecision.DENIED
                    reader
                },
            )
        for (expiresAt in listOf(now.plusSeconds(60), now.minusSeconds(60))) {
            bound(fill, expiresAt)
            denials.forEach { (what, readerOf) ->
                withClue("$what, expires $expiresAt") {
                    val reads =
                        listOf<
                            (
                                ResultReader,
                            ) -> Any?,
                        >({ results.page(executionId, it, 0, 1) }, { results.describe(executionId, it) })
                    reads.forEach { read ->
                        val refused = shouldThrow<DatapipelinesException> { read(readerOf()) }
                        refused.code shouldBe PipelineErrorCodes.Result.EXECUTION_NOT_FOUND
                    }
                    policy.decision = ResultAccessDecision.ALLOWED
                }
            }
        }
        verify(exactly = 0) { store.page(any(), any(), any()) }
        verify(exactly = 0) { store.describe(any(), any()) }
    }

    @Test
    fun `a route claim has to match the concrete path, method and operation on an endpoint run`() {
        bound(ResultReference.ExecutionSpecific(executionId))
        results.requireAuthorized(executionId, endpointReader)

        listOf(origin.copy(method = "POST"), origin.copy(operationId = "endpoint:2"), origin.copy(operationId = null)).forEach {
            shouldThrow<DatapipelinesException> { results.requireAuthorized(executionId, endpointReader.copy(route = it)) }
                .code shouldBe PipelineErrorCodes.Result.EXECUTION_NOT_FOUND
        }

        bound(ResultReference.ExecutionSpecific(executionId), audience = ResultAudience.WORKSPACE)
        shouldThrow<DatapipelinesException> {
            results.requireAuthorized(executionId, endpointReader)
        }
    }

    @Test
    fun `admission pins authorize even when content has not been bound or was pruned`() {
        every { bindings.locate(executionId) } returns
            ResultLocation.Admitted(
                executionId,
                ResultAccessPins(caller, caller, workspace, ResultAudience.ENDPOINT, "GET", "/orders/1", "endpoint:1", 1),
                referenceRequired = true,
            )
        results.requireAuthorized(executionId, endpointReader)
        results.describe(executionId, endpointReader).shouldBeNull()
        shouldThrow<DatapipelinesException> {
            results.describe(executionId, endpointReader.copy(route = origin.copy(normalizedRoute = "/orders/2")))
        }.code shouldBe PipelineErrorCodes.Result.EXECUTION_NOT_FOUND
        verify(exactly = 0) { store.describe(any(), any()) }
    }

    @Test
    fun `shared content is withheld without the primary's proof, and a removed one reads as expired`() {
        bound(fill)
        every { store.page(fill, 0, 10) } returns page()

        authority = { FillAuthority.GONE }
        results.page(executionId, reader, 0, 10).shouldBeNull()
        val unproven = listOf({ FillAuthority.UNPROVEN }, { throw QueryTimeoutException("primary down at 10.0.0.9") })
        unproven.forEach { answer ->
            authority = answer
            val refused = shouldThrow<DatapipelinesException> { results.page(executionId, reader, 0, 10) }
            refused.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
            refused.details["reason"] shouldBe "authority_unavailable"
            (refused.message + refused.details) shouldNotContain "10.0.0.9"
        }
        verify(exactly = 0) { store.page(any(), any(), any()) }
    }

    @Test
    fun `content that is removed while it is read is not delivered`() {
        bound(fill)
        var asked = 0
        authority = { if (++asked == 1) FillAuthority.SERVABLE else FillAuthority.GONE }
        every { store.page(fill, 0, 10) } returns page()

        results.page(executionId, reader, 0, 10).shouldBeNull()
        verify(exactly = 1) { store.page(fill, 0, 10) }
    }

    @Test
    fun `an execution's own content needs no proof from the primary`() {
        authority = { error("not asked") }
        val own = ResultReference.ExecutionSpecific(executionId)
        bound(own)
        val page = page()
        every { store.page(own, 0, 10) } returns page

        results.page(executionId, reader, 0, 10) shouldBe page
    }

    @Test
    fun `an expired binding is an expiry and the store is not asked`() {
        bound(fill, now)
        results.describe(executionId, reader).shouldBeNull()

        every { bindings.locate(executionId) } returns ResultLocation.Unbound
        results.describe(executionId, reader).shouldBeNull()
        verify(exactly = 0) { store.describe(any(), any()) }
    }

    @Test
    fun `live content that is missing or unreadable is unavailable, and the answer names no shared key`() {
        bound(fill)
        val faults =
            listOf<() -> ResultPage?>(
                { null },
                { throw QueryTimeoutException("command timed out on ${fill.locator}") },
                { throw DatapipelinesException(PipelineErrorCodes.Result.STORAGE_UNAVAILABLE, "cannot read ${fill.locator}") },
            )
        faults.forEach { fault ->
            every { store.page(any(), any(), any()) } answers { fault() }
            val refused = shouldThrow<DatapipelinesException> { results.page(executionId, reader, 0, 10) }

            refused.code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
            refused.details["reason"] shouldBe "content_unreadable"
            (refused.message + refused.details) shouldNotContain "dp:cache"
        }
    }

    @Test
    fun `missing content one millisecond before expiry is unavailable unless policy removed it`() {
        every { store.page(any(), any(), any()) } returns null
        bound(fill, now.plusMillis(1))
        shouldThrow<DatapipelinesException> { results.page(executionId, reader, 0, 10) }
            .code shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE

        // The profile is no longer offered, so the cleanup deleted the bytes before their recorded expiry.
        bound(fill, now.plusSeconds(600), profile = ResultRetentionProfile.EXTENDED)
        results(ResultConfig(extendedEnabled = false)).page(executionId, reader, 0, 10).shouldBeNull()
    }

    @Test
    fun `authorizedPage uses one repository query at any offset in the default configuration`() {
        val defaultResults =
            ExecutionResults(store, ResultBindings.EXECUTION_OWNED, ResultRetentionPolicy(ResultConfig(), clock), clock = clock)
        val row =
            ExecutionRecord(
                executionId = executionId,
                pipelineId = UUID.randomUUID(),
                pipelineVersion = 1,
                status = ExecutionStatus.SUCCESS,
                parametersJson = "{}",
                executedBy = caller,
                triggeredVia = ExecutionTrigger.REST,
                resultReferenceRequired = true,
                resultAccess = ResultAccessPins(caller, caller, workspace, ResultAudience.WORKSPACE, "REST", "/p", "op", 1),
            )
        val cases = listOf(0 to 2, 10_000 to 2, 10_000 to 21, 10_000 to 51)
        for ((offset, limit) in cases) {
            withClue("offset=$offset limit=$limit") {
                var queries = 0
                val page =
                    defaultResults.authorizedPage(reader, offset, limit) { lim, off ->
                        queries++
                        List(minOf(lim, (20_000 - off).coerceAtLeast(0))) { row }
                    }
                queries shouldBe 1
                page.size shouldBe limit
            }
        }
    }

    @Test
    fun `authorizedPage under a sharing policy scans in fixed batches, excludes refused rows and caps deep offsets`() {
        val selectivePolicy =
            object : ResultSharingProvider {
                override fun grant(
                    request: ExecuteRequest,
                    values: Map<String, Any?>,
                ): ResultSharingGrant? = null

                override fun currentGenerations(grant: ResultSharingGrant): Map<String, Long> = emptyMap()

                override fun authorize(
                    binding: ExecutionResultBinding,
                    reader: ResultReader,
                ): ResultAccessDecision = ResultAccessDecision.DENIED

                override fun authorize(
                    executionId: UUID,
                    pins: ResultAccessPins,
                    reader: ResultReader,
                ): ResultAccessDecision = ResultAccessDecision.DENIED
            }
        val policyResults =
            ExecutionResults(store, bindings, ResultRetentionPolicy(ResultConfig(), clock), selectivePolicy, clock = clock)
        val deniedPins =
            ResultAccessPins(caller, caller, workspace, ResultAudience.WORKSPACE, "REST", "/p", "op", 1, policyGranted = true)
        val allowedPins = deniedPins.copy(policyGranted = false)
        val dataset =
            List(240) { idx ->
                ExecutionRecord(
                    executionId = UUID(0L, idx.toLong()),
                    pipelineId = UUID.randomUUID(),
                    pipelineVersion = 1,
                    status = ExecutionStatus.SUCCESS,
                    parametersJson = "{}",
                    executedBy = caller,
                    triggeredVia = ExecutionTrigger.REST,
                    resultReferenceRequired = true,
                    resultAccess = if (idx % 2 == 0) deniedPins else allowedPins,
                )
            }
        var filteredQueries = 0
        val slice =
            policyResults.authorizedPage(reader, offset = 100, limit = 2) { lim, off ->
                filteredQueries++
                dataset.drop(off).take(lim)
            }
        filteredQueries shouldBe 1
        slice.map { it.executionId } shouldBe listOf(UUID(0L, 201L), UUID(0L, 203L))

        val allowedRow = dataset[1]
        for (deepOffset in listOf(10_000, 1_000_000)) {
            withClue("deepOffset=$deepOffset") {
                var cappedQueries = 0
                val deepPage =
                    policyResults.authorizedPage(reader, offset = deepOffset, limit = 2) { lim, off ->
                        cappedQueries++
                        List(minOf(lim, (50_000 - off).coerceAtLeast(0))) { allowedRow }
                    }
                cappedQueries shouldBe ExecutionResults.MAX_AUTHORIZED_SCAN_BATCHES
                deepPage shouldBe emptyList()
            }
        }
    }

    private fun bound(
        reference: ResultReference,
        expiresAt: Instant = now.plusSeconds(60),
        audience: ResultAudience = ResultAudience.ENDPOINT,
        profile: ResultRetentionProfile? = null,
    ) {
        every { bindings.locate(executionId) } returns
            ResultLocation.Bound(
                ExecutionResultBinding(
                    executionId = executionId,
                    reference = reference,
                    pins = ResultAccessPins(caller, caller, workspace, audience, "GET", "/orders/1", "endpoint:1", 1),
                    resource = PinnedResource(UUID.randomUUID(), 1),
                    attribution = ResultAttribution("ENDPOINT", profile = profile, pipelineName = "reports/x", writtenAt = now),
                    expiresAt = expiresAt,
                ),
            )
    }

    private fun page() = ResultPage(emptyList(), emptyList(), 50, 50, 240, now.plusSeconds(60))
}
