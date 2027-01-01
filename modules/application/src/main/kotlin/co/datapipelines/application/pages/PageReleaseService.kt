package co.datapipelines.application.pages

import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignHead
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.ExpectedDesign
import java.util.UUID

/** A page release addresses only its own version series. */
class PageReleaseService(
    private val commands: DesignCommands,
) {
    @OptIn(DesignReleaseEntry::class)
    @Suppress("LongParameterList")
    fun release(
        workspaceId: UUID,
        pageId: UUID,
        expected: ExpectedDesign,
        actor: UUID,
        probeInputs: Map<String, String>? = null,
        approvedSources: Map<String, UUID>? = null,
        preAcquiredAdmission: PagesExecutionAdmissionHandle? = null,
        beforeTransitionCommit: (() -> Unit)? = null,
        onSliceDispatched: ((bindingId: String, offset: Long, admissionId: String, deadlineNanos: Long) -> Unit)? = null,
        beforeWrite: () -> Unit = DesignCommands.NOOP_BEFORE_WRITE,
    ): DesignHead =
        commands.release(
            address = DesignAddress(workspaceId, DesignKind.PAGE, pageId),
            expected = expected,
            actor = actor,
            probeInputs = probeInputs,
            approvedSources = approvedSources,
            preAcquiredAdmission = preAcquiredAdmission,
            beforeTransitionCommit = beforeTransitionCommit,
            onSliceDispatched = onSliceDispatched,
            beforeWrite = beforeWrite,
        )

    @OptIn(DesignReleaseEntry::class)
    @Suppress("LongParameterList")
    fun releaseCoupled(
        workspaceId: UUID,
        pageId: UUID,
        expected: ExpectedDesign,
        actor: UUID,
        probeInputs: Map<String, String>? = null,
        approvedSources: Map<String, UUID>? = null,
        preAcquiredAdmission: PagesExecutionAdmissionHandle? = null,
        beforeTransitionCommit: (() -> Unit)? = null,
        onSliceDispatched: ((bindingId: String, offset: Long, admissionId: String, deadlineNanos: Long) -> Unit)? = null,
        beforeWrite: () -> Unit = DesignCommands.NOOP_BEFORE_WRITE,
        sitePlan: (co.datapipelines.pages.CompileResult.Compiled) -> CoupledSiteTransitionPlan,
    ): CoupledPageTransition =
        commands.releasePageCoupled(
            address = DesignAddress(workspaceId, DesignKind.PAGE, pageId),
            expected = expected,
            actor = actor,
            probeInputs = probeInputs,
            approvedSources = approvedSources,
            preAcquiredAdmission = preAcquiredAdmission,
            beforeTransitionCommit = beforeTransitionCommit,
            onSliceDispatched = onSliceDispatched,
            beforeWrite = beforeWrite,
            sitePlan = sitePlan,
        )
}
