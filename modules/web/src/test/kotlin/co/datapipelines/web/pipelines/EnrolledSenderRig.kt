package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.PostgresStatementCeiling
import co.datapipelines.application.dependencies.ReleaseDependencyFamilies
import co.datapipelines.application.dependencies.ReleasePlanningDeadline
import co.datapipelines.application.dependencies.ReleasePlanningWalk
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.PromotionSendRecord
import co.datapipelines.application.promotion.PromotionSendRepository
import co.datapipelines.auth.Permission
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.auth.RoleRequiredException
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.pipeline.release.PipelineDependencySource
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.config.DesignFamilyConfiguration
import co.datapipelines.web.pages.EnrolledWriterRig
import com.fasterxml.jackson.databind.JsonNode
import io.mockk.every
import io.mockk.mockk
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

/**
 * The production sender over the shared PostgreSQL: one workspace whose releases are in ordinary storage, the real planner,
 * walk, payload builder, saved operations and [PromotionSendFence], and the live inventory of a second, stock deployment.
 * Only the HTTP client is a double: it records what is handed to it and answers as the target would.
 */
internal class EnrolledSenderRig(
    source: DataSource,
    enrolled: EnrolledWriterRig?,
) {
    val home = EnrolledReceiverRig(source, enrolled)

    /** Its reads run on connections of their own, so a tapped [source] counts the sender's statements alone. */
    private val target = EnrolledReceiverRig(SharedPostgres.dataSource(), null)
    private val named = NamedParameterJdbcTemplate(home.jdbc)
    private val manager = DataSourceTransactionManager(source)
    private val ceiling = PostgresStatementCeiling(source)
    private val operations = PromotionSendRepository(named)
    private val stored = PromotionStoredReleases(home.registry, home.stagedVersions)

    /** The family of every step handed to the peer client, in order. */
    val pushed = mutableListOf<String>()

    /** Runs when a step is handed over, before the target answers it. */
    var onPush: (PromotionWire.PushStep) -> PromotionTargetClient.Pushed = ::applied

    /** The receipt a lookup of an unanswered step finds, and what a settlement answers. */
    var found: JsonNode? = null
    var settlement: PromotionTargetClient.Reconciled = PromotionTargetClient.Reconciled.Unreachable("no answer")
    var settlements = 0
        private set

    /** Runs on every inventory read of the target. */
    var onInventory: () -> Unit = {}

    /** False once the promoter's authority is withdrawn. */
    var authorized = true

    private val client =
        mockk<PromotionTargetClient> {
            every { targetBaseUrl } returns "http://target.invalid"
            every { inventory(any()) } answers { inventoryNow() }
            every { cachedInventory(any()) } answers { PromotionTargetClient.CachedInventory.Present(inventoryNow()) }
            every { inventoryLookup(any(), any(), any()) } answers { lookup() }
            every { invalidate(any()) } returns Unit
            every { push(any(), any()) } answers {
                val step = PromotionWireParser.EXACT_STRICT_MAPPER.readValue(secondArg<ByteArray>(), PromotionWire.PushStep::class.java)
                pushed += step.family
                onPush(step)
            }
            every { reconcile(any(), any()) } answers {
                settlements++
                settlement
            }
        }

    val service =
        PromotionService(
            client = client,
            promotionProperties = PromotionProperties(),
            deploymentName = "dev",
            views = PromotableViews(stored, client, mockk(), mockk(), home.registry),
            sourceReads = PromotionSourceReads(stored, walk(), ceiling, ReleasePlanningWalk.planningTransaction(manager)),
            payloads = PromotionStepPayloads(home.registry, home.stagedVersions),
            registry = home.registry,
            sendRepository = operations,
            sendFence =
                enrolled?.let {
                    PromotionSendFence(it.continuity) { _, _ ->
                        if (!authorized) throw RoleRequiredException(Permission.PROMOTION_PROMOTE, null, home.workspaceName)
                    }
                },
        )

    /** One released shape and one released page pinning it, saved by the production receiver. */
    fun releaseDesigns() {
        val receiver = home.receiver
        receiver.applyPush(home.designStep(EnrolledReceiverRig.shape, stamp = home.stamp()), home.peer)
        receiver.applyPush(home.designStep(EnrolledReceiverRig.recordPage(), stamp = home.stamp()), home.peer)
    }

    /** One released pipeline, whose selection token is answered. */
    fun releasePipeline(name: String): String {
        home.receiver.applyPush(home.pipelineStep(name), home.peer)
        return name
    }

    fun press(vararg selection: Pair<FamilyKey, String>): PromotionRun =
        service.promoteSelection(
            home.workspace,
            home.workspaceName,
            home.actor,
            lensed = false,
            selection = selection.groupBy({ it.first }, { it.second }),
        )

    fun resume(): PromotionRun = service.resumeOperation(home.workspace, home.workspaceName, home.actor, record().operationId)

    /** The workspace's one saved operation, read on a connection of its own. */
    fun record(): PromotionSendRecord = checkNotNull(recordOrNull()) { "no saved operation" }

    fun recordOrNull(): PromotionSendRecord? =
        home.jdbc
            .queryForList("SELECT operation_id FROM promotion_send WHERE workspace_id = ?", UUID::class.java, home.workspace)
            .singleOrNull()
            ?.let { operations.findByOperation(home.workspace, it) }

    fun receipts(): Set<Int> = PromotionSendState.decodeReceipts(record().receiptsJson).keys

    fun resumable(): Boolean = service.incompleteOperations(home.workspace, home.actor).size == 1

    fun receiptOf(step: PromotionWire.PushStep): PromotionWire.StepReceipt =
        PromotionWire.StepReceipt(
            operationId = step.operationId,
            stepId = step.stepId,
            planSha256 = step.planSha256,
            payloadSha256 = step.payloadSha256,
            workspace = step.workspace,
            family = step.family,
            formatVersion = step.formatVersion,
            objects =
                step.entries.map {
                    val outcome =
                        PromotionWire.ReceiptOutcome(it.version, it.bodyHash, PromotionWire.RESULT_ADDED, PromotionWire.VISIBILITY_ELIGIBLE)
                    PromotionWire.ReceiptObject(identity = it.identity, objectCreated = true, outcomes = listOf(outcome))
                },
            counts = PromotionWire.ReceiptCounts(objects = step.entries.size, added = step.entries.size, unchanged = 0, staged = 0),
            lakeWarnings = PromotionWire.LakeWarnings.NOT_COMPARED,
        )

    fun applied(step: PromotionWire.PushStep): PromotionTargetClient.Pushed = PromotionTargetClient.Pushed.Applied(receiptOf(step))

    private fun inventoryNow(): PromotionWire.Inventory {
        onInventory()
        return target.inventory.inventoryOf(target.workspaceName).copy(workspace = home.workspaceName)
    }

    private fun lookup(): PromotionWire.InventoryLookup =
        inventoryNow().let {
            PromotionWire.InventoryLookup(
                deployment = it.deployment,
                workspace = it.workspace,
                authoringEnabled = it.authoringEnabled,
                datasources = it.datasources,
                families = it.families,
                receipt = found,
            )
        }

    private fun walk(): ReleasePlanningWalk {
        val designs = DesignFamilyConfiguration(named, home.pipelines, home.commands, home.writer, mockk())
        val pipelines = ReleaseDependencyFamilies.descriptor(ReleaseFamily.PIPELINE, PipelineDependencySource(home.pipelines), ceiling)
        return ReleasePlanningWalk(
            FamilyRegistry(listOf(pipelines, designs.shapeDependencyFamily(ceiling), designs.pageDependencyFamily(ceiling))),
            ReleaseBounds(),
            ReleasePlanningWalk.planningTransaction(manager),
            ReleasePlanningWalk.speculativeReads(manager),
            ReleasePlanningDeadline.after(Duration.ofSeconds(BUDGET)),
        )
    }

    companion object {
        val PAGE = BuiltInPromotableFamilies.PAGE.key to EnrolledReceiverRig.recordPage().name
        private const val BUDGET = 30L
    }
}
