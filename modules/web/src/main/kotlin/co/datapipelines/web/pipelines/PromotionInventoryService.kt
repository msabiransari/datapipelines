package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.PromotionPayloadJson
import co.datapipelines.application.promotion.PromotionReceiveRepository
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceNotFoundException
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pipeline.release.ReleaseRefusal
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * The RECEIVER's envelope v1 answer to `GET /api/v1/promotion/inventory` (rest-api §18.1, #1291 A1/A3).
 *
 * Advertises every registered portable family from [PromotionStoredReleases.registry] with its transfer
 * classification, supported format versions, declared capabilities, and exact eligible + staged stored releases.
 * When paired `operation_id` and `step_id` are supplied, returns an uncached peer-bound [PromotionWire.InventoryLookup]
 * carrying the exact committed receipt for the authenticated peer or JSON `null`.
 */
class PromotionInventoryService(
    private val workspaces: WorkspaceRepository,
    private val datasources: DatasourceRegistry,
    private val deploymentName: String,
    private val authoringEnabled: Boolean,
    private val storedReleases: PromotionStoredReleases,
    private val receiveRepository: PromotionReceiveRepository? = null,
    private val businessEnabled: Boolean = false,
    /** Present on an enrolled deployment only (#1349 A2): the witness the whole answer is pinned to. */
    private val continuity: WorkspaceContinuity? = null,
    private val retained: RetainedPageInventory? = null,
    private val snapshot: TransactionTemplate? = null,
) {
    /** Normal scoped inventory (omits `receipt`). */
    fun inventoryOf(workspaceName: String): PromotionWire.Inventory {
        val workspaceId = workspaceIdOf(workspaceName)
        return pinned(workspaceId) {
            PromotionWire.Inventory(
                envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                deployment = deploymentName,
                workspace = workspaceName,
                authoringEnabled = authoringEnabled,
                businessEnabled = businessEnabled,
                datasources = datasourceNames(workspaceId),
                lakeTableStates = true,
                families = familiesOf(workspaceId),
            )
        }
    }

    /**
     * Uncached peer-bound inventory + receipt lookup for A3 reconciliation: returns the exact committed receipt
     * ONLY when [operationId] is bound to the exact authenticated receiver-local [peer] (actor + key ID or
     * `system_promotion_peer`) and this deployment; otherwise `receipt = null` without disclosing other peers' records.
     */
    fun inventoryWithReceipt(
        workspaceName: String,
        operationId: UUID,
        stepId: Int,
        peer: AuthenticatedPrincipal,
    ): PromotionWire.InventoryLookup {
        val workspaceId = workspaceIdOf(workspaceName)
        return pinned(workspaceId) {
            val receiptNode =
                receiveRepository
                    ?.findReceive(workspaceId, operationId)
                    ?.takeIf {
                        it.peerActorId == peer.userId &&
                            it.peerKeyId == peerKeyIdOf(peer) &&
                            it.targetDeployment == deploymentName
                    }?.let { receiveRepository.findReceipt(workspaceId, operationId, stepId) }
                    ?.let { PromotionPayloadJson.tree(it.receiptBytes) }
            PromotionWire.InventoryLookup(
                envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                deployment = deploymentName,
                workspace = workspaceName,
                authoringEnabled = authoringEnabled,
                businessEnabled = businessEnabled,
                datasources = datasourceNames(workspaceId),
                lakeTableStates = true,
                families = familiesOf(workspaceId),
                receipt = receiptNode,
            )
        }
    }

    /**
     * The enrolled read fence of the whole answer (#1349 A2). On an enrolled deployment that carries the page family, the
     * workspace is pinned before the first read and proved unchanged after the snapshot transaction has closed, so no
     * witness read holds a metadata connection. A confirmed hold (409 page.recovery_hold) or pending or unverifiable
     * continuity (503 page.unavailable) withholds everything [read] produced, the receipt included.
     */
    private fun <T> pinned(
        workspaceId: UUID,
        read: () -> T,
    ): T {
        val witness = continuity?.takeIf { storedReleases.registry.isPortable(RetainedExposure.PAGE) } ?: return read()
        val pin = witness.pin(workspaceId)
        val answer = read()
        witness.revalidate(pin)
        return answer
    }

    /** The names of the datasources [workspaceId] may use here, sorted. */
    fun datasourceNames(workspaceId: UUID): List<String> = datasources.listVisible(workspaceId = workspaceId).map { it.name }.sorted()

    /** The workspace id behind [workspaceName]. */
    fun workspaceIdOf(workspaceName: String): UUID = contextFor(workspaceName).id

    /** The resolved workspace context for [workspaceName], or [WorkspaceNotFoundException]. */
    fun contextFor(workspaceName: String): WorkspaceContext =
        workspaces.findByName(workspaceName)?.let { WorkspaceContext(it.id, it.name) }
            ?: throw WorkspaceNotFoundException(workspaceName)

    private fun familiesOf(workspaceId: UUID): Map<String, PromotionWire.FamilyInventory> =
        snapshot?.execute { classify(workspaceId) } ?: classify(workspaceId)

    /**
     * Called inside the receiver's workspace transaction, after exact receipt replay. It asks the witness nothing: a page
     * or shape step runs under its own reservation, and a step of another family is not checked against Pages continuity.
     */
    internal fun retainedUnderLock(
        workspaceId: UUID,
        family: FamilyKey,
    ): RetainedExposure.Complete? {
        if (!storedReleases.registry.isPortable(RetainedExposure.PAGE)) return null
        val families = classify(workspaceId)
        return RetainedExposure.project(families) ?: throw DatapipelinesException(
            code = PromotionFamilies.releaseCode(family, ReleaseRefusal.METADATA_UNAVAILABLE, storedReleases.registry),
            message = "Retained releases could not be classified.",
            details = emptyMap(),
        )
    }

    private fun classify(workspaceId: UUID): Map<String, PromotionWire.FamilyInventory> {
        val stagedByFamily =
            storedReleases.stagedVersions
                ?.listByWorkspace(workspaceId)
                .orEmpty()
                .groupBy { it.family }
        val result = LinkedHashMap<String, PromotionWire.FamilyInventory>()
        storedReleases.registry.portable.forEach { family ->
            val desc = family.descriptor
            val staged = stagedByFamily[desc.key].orEmpty()
            result[desc.key.wire] =
                PromotionWire.FamilyInventory(
                    transferClassification = desc.classification.wire,
                    formatVersions = desc.supportedFormatVersions.sorted(),
                    capabilities = desc.transportCapabilities,
                    storedReleases = storedReleases.inventoryReleases(workspaceId, desc.key, staged),
                )
        }
        val page = result[RetainedExposure.PAGE.wire] ?: return result
        val fact =
            try {
                retained?.fact(workspaceId, deploymentName, result, storedReleases.registry)
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: NoSuchElementException) {
                null
            } catch (_: DeadlineExceeded) {
                null
            } catch (_: co.datapipelines.application.dependencies.StatementBoundReached) {
                null
            } catch (_: org.springframework.dao.DataAccessException) {
                null
            }
        val capability = RetainedExposure.CAPABILITY to (fact ?: mapOf("available" to false))
        result[RetainedExposure.PAGE.wire] = page.copy(capabilities = page.capabilities + capability)
        return result
    }

    companion object {
        /** Distinct peer key identity when the authenticated promotion peer carries no key ID. */
        const val SYSTEM_PROMOTION_PEER = "system_promotion_peer"

        /** Receiver-local peer key identity bound onto `promotion_receive` (never trusting sender fingerprints). */
        fun peerKeyIdOf(peer: AuthenticatedPrincipal): String = peer.keyId?.takeIf { it.isNotBlank() } ?: SYSTEM_PROMOTION_PEER
    }
}
