package co.datapipelines.executor

import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.pipeline.ResultRetentionProfile
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** #1288 A.1/A.3 — which runs may even be considered, and that anything unknown is not. */
class ResultReusePlannerTest {
    private val policy = GrantingPolicy()
    private val request = Fixtures.request(ReuseFixtures.cachedPipeline(), readOnly = true)
    private val retention =
        ResolvedResultRetention(300, ResultRetentionProfile.SHORT, cacheDeclared = true, workspaceId = request.workspaceId)

    private fun plan(
        request: ExecuteRequest = this.request,
        retention: ResolvedResultRetention? = this.retention,
        provider: ResultSharingProvider = policy,
        dependencies: ResultDependencies? = ReuseFixtures.DEPENDENCIES,
        restore: ResultRestoreState? = READY,
    ): ReusePlan? {
        val context = RunContext.create(OrgContext.DEFAULTS, request.pipeline, request.parameters, UUID.randomUUID(), Instant.now())
        return ResultReusePlanner(ResultSharing(provider, { dependencies })).plan(request, context, retention, restore)
    }

    @Test
    fun `an eligible run is planned under the restore epoch the server stated, whatever the policy says of it`() {
        val plan = plan().shouldNotBeNull()

        plan.restore shouldBe READY
        plan.grant.identity["installation_id"] shouldBe IdentityValue.of(READY.installationId)
        plan.grant.identity["restore_epoch"] shouldBe IdentityValue.of("7")
        plan.grant.pins.policyGranted shouldBe true
    }

    @Test
    fun `another namespace leaves the digest alone, and another epoch or installation changes it`() {
        val digest = plan().shouldNotBeNull().digest

        plan(restore = READY.copy(namespaceId = UUID.randomUUID())).shouldNotBeNull().digest shouldBe digest
        plan(restore = READY.copy(epoch = 8)).shouldNotBeNull().digest shouldNotBe digest
        plan(restore = READY.copy(installationId = UUID.randomUUID())).shouldNotBeNull().digest shouldNotBe digest
    }

    @Test
    fun `the targets name everything the result was made from and for`() {
        plan().shouldNotBeNull().targets shouldBe
            setOf(
                ResultTarget.Workspace(request.workspaceId).hash(),
                ResultTarget.Subject(request.userId).hash(),
                ResultTarget.Scope(mapOf("tenant" to "tenant-1")).hash(),
                ResultTarget.Pipeline("p").hash(),
            )
    }

    @Test
    fun `the application's policy grants nothing`() {
        plan(provider = ResultSharingProvider.NONE).shouldBeNull()
    }

    @Test
    fun `a run that writes, has no output of its own, or was not declared is never shared`() {
        val excluded =
            mapOf(
                "not read-only" to request.copy(readOnly = false),
                "a child" to request.copy(rootExecutionId = UUID.randomUUID()),
                "a direct sink" to request.copy(directSink = mockk()),
                "a write transaction" to request.copy(localWriteTransaction = mockk()),
                "an authoring reference" to request.copy(reference = mockk()),
                "a capture" to request.copy(valueCapture = mockk()),
                "a relayed end user" to request.copy(endUserIdentity = mockk()),
                "a physical worker" to request.copy(physicalWorker = { AutoCloseable { } }),
                "private node values" to request.copy(privateNodeValues = true),
                "bounded diagnostics" to request.copy(boundedDiagnosticsRequired = true),
                "no caller node" to
                    request.copy(pipeline = Fixtures.pipeline(listOf(Fixtures.node("q", output = NodeOutput.Tempdb("t"))))),
            )

        excluded.forEach { (what, run) -> withClue(what) { plan(request = run).shouldBeNull() } }
        plan(retention = null).shouldBeNull()
        plan(retention = retention.copy(cacheDeclared = false)).shouldBeNull()
        plan(retention = retention.copy(profile = null)).shouldBeNull()
    }

    @Test
    fun `an unresolved graph, a partial grant and a value with no encoding are not shared`() {
        plan(dependencies = null).shouldBeNull()

        fun provider(change: (ResultSharingGrant) -> ResultSharingGrant) =
            object : ResultSharingProvider by policy {
                override fun grant(
                    request: ExecuteRequest,
                    values: Map<String, Any?>,
                ) = policy.grant(request, values)?.let(change)
            }
        ResultIdentityFields.REQUIRED_CONTEXT.forEach { name ->
            withClue(name) { plan(provider = provider { it.copy(identity = it.identity - name) }).shouldBeNull() }
        }
        plan(provider = provider { it.copy(identity = it.identity + ("scope" to IdentityValue.Text("\uD800"))) }).shouldBeNull()
    }

    private companion object {
        val READY = ResultRestoreState(UUID.randomUUID(), 7, UUID.randomUUID(), RestoreMode.READY)
    }
}
