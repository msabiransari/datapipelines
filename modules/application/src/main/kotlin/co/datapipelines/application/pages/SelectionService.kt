package co.datapipelines.application.pages

import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignHead
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.ExpectedDesign
import java.util.UUID

/** The transport binds the actor and workspace before addressing a single version. */
data class SelectionCommand(
    val address: DesignAddress,
    val operation: DesignTransition,
    val expected: ExpectedDesign,
    val actor: UUID,
    val probeInputs: Map<String, String>? = null,
    val approvedSources: Map<String, UUID>? = null,
    val preAcquiredAdmission: PagesExecutionAdmissionHandle? = null,
    val beforeTransitionCommit: (() -> Unit)? = null,
    val onSliceDispatched: ((bindingId: String, offset: Long, admissionId: String, deadlineNanos: Long) -> Unit)? = null,
    val beforeWrite: () -> Unit = DesignCommands.NOOP_BEFORE_WRITE,
)

/** The private deployment has no site tenant. A later operational assembly must own both pointers. */
data class DesignReceipt(
    val id: UUID,
    val designRevision: Long,
    val currentVersion: Int?,
)

/** A plan is an observation only. Commit evaluates the addressed transition again under the workspace lock. */
class SelectionService(
    private val commands: DesignCommands,
    private val pages: PageReleaseService,
    private val shapes: ShapeReleaseService,
    override val protocolVersion: Int = 1,
) : PagesWriterAdapter {
    override val adapterId: String = PagesWriterInventory.DESIGN_SELECTION

    fun plan(request: SelectionCommand): DesignReceipt = commands.plan(request.address, request.expected, request.operation).receipt()

    fun commit(request: SelectionCommand): DesignReceipt {
        val address = request.address
        val expected = request.expected
        val actor = request.actor
        val head =
            when (request.operation) {
                DesignTransition.RELEASE -> {
                    when (address.kind) {
                        DesignKind.PAGE -> {
                            pages.release(
                                workspaceId = address.workspaceId,
                                pageId = address.id,
                                expected = expected,
                                actor = actor,
                                probeInputs = request.probeInputs,
                                approvedSources = request.approvedSources,
                                preAcquiredAdmission = request.preAcquiredAdmission,
                                beforeTransitionCommit = request.beforeTransitionCommit,
                                onSliceDispatched = request.onSliceDispatched,
                                beforeWrite = request.beforeWrite,
                            )
                        }

                        DesignKind.SHAPE -> {
                            shapes.release(address.workspaceId, address.id, expected, actor, request.beforeWrite)
                        }
                    }
                }

                else -> {
                    commands.change(address, expected, request.operation, actor, request.beforeWrite)
                }
            }
        return head.receipt()
    }

    /** Commits a coupled page RELEASE or SWITCH inside ONE reservation and SQL transaction (#1354-r2.5). */
    fun commitCoupledPage(
        request: SelectionCommand,
        runProbeOnSwitch: Boolean = false,
        sitePlan: (co.datapipelines.pages.CompileResult.Compiled) -> CoupledSiteTransitionPlan,
    ): CoupledPageTransition {
        val address = request.address
        require(address.kind == DesignKind.PAGE) { "Coupled commit applies only to pages" }
        return when (request.operation) {
            DesignTransition.RELEASE -> {
                pages.releaseCoupled(
                    workspaceId = address.workspaceId,
                    pageId = address.id,
                    expected = request.expected,
                    actor = request.actor,
                    probeInputs = request.probeInputs,
                    approvedSources = request.approvedSources,
                    preAcquiredAdmission = request.preAcquiredAdmission,
                    beforeTransitionCommit = request.beforeTransitionCommit,
                    onSliceDispatched = request.onSliceDispatched,
                    beforeWrite = request.beforeWrite,
                    sitePlan = sitePlan,
                )
            }

            DesignTransition.SWITCH -> {
                commands.switchPageCoupled(
                    address = address,
                    expected = request.expected,
                    actor = request.actor,
                    runProbe = runProbeOnSwitch,
                    probeInputs = request.probeInputs,
                    approvedSources = request.approvedSources,
                    beforeTransitionCommit = request.beforeTransitionCommit,
                    beforeWrite = request.beforeWrite,
                    sitePlan = sitePlan,
                )
            }

            else -> {
                error("Coupled commit supports only RELEASE and SWITCH, got ${request.operation}")
            }
        }
    }

    private fun DesignHead.receipt() = DesignReceipt(address.id, revision, currentVersion)
}
