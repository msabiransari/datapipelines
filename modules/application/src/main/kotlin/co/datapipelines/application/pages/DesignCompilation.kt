package co.datapipelines.application.pages

import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileContext
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DescribeOutcome
import co.datapipelines.pages.DescribeRequest
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignCompiler
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.DesignReferences
import co.datapipelines.pages.DesignResolver
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.ObjectReference
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PipelineResolution
import co.datapipelines.pages.ProbeRefusal
import co.datapipelines.pages.ReadOutcome
import co.datapipelines.pages.ReadRequest
import co.datapipelines.pages.ReleaseProbe
import co.datapipelines.pages.ShapeResolution
import co.datapipelines.pages.SourceReader
import co.datapipelines.pages.TemporaryReason
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionStatus
import java.sql.Connection
import java.util.UUID

/** The provider describes no source and executes no graph until #1352 supplies a reader. */
class ClosedDesignReader : SourceReader {
    override fun describe(request: DescribeRequest): DescribeOutcome = DescribeOutcome.ProviderUnavailable

    override fun read(request: ReadRequest): ReadOutcome =
        ReadOutcome.Temporary(TemporaryReason.AUTHORITY_UNAVAILABLE, "Page source execution is unavailable")
}

/** Reconstruct the context at each entry point, including a fresh resolver on the writer's own connection. */
class DesignCompilation(
    private val compiler: DesignCompiler,
    private val pipelines: PipelineRepository,
    private val reader: SourceReader,
    private val limits: DesignLimits,
    private val presentation: PagesPresentation,
) {
    fun probe(
        address: DesignAddress,
        compiled: CompileResult.Compiled,
        inputs: Map<String, String>? = null,
        approvedSources: Map<String, UUID> = emptyMap(),
    ): ProbeRefusal? {
        val activeCtx = PagesActiveReadContext.currentContext()
        val effectiveApproved = if (approvedSources.isNotEmpty()) approvedSources else activeCtx?.approvedSources.orEmpty()
        val approved = effectiveApproved.entries.map { (k, v) -> "$k=$v" }
        val cancellation =
            if (activeCtx != null) {
                co.datapipelines.pages.ReadCancellation { activeCtx.isCancelled() || activeCtx.isExpired() }
            } else {
                co.datapipelines.pages.ReadCancellation.NEVER
            }
        return try {
            val refusal =
                ReleaseProbe(
                    reader = reader,
                    projectedBytes = limits.maxProjectedBytes,
                    presentation = presentation,
                    approvedSources = { approved },
                ).checkWithDeadline(
                    workspaceId = address.workspaceId.toString(),
                    compiled = compiled,
                    inputs = inputs,
                    deadlineNanos = activeCtx?.deadlineNanos,
                    externalCancellation = cancellation,
                )
            when (activeCtx?.currentWholeFailure()) {
                is PagesWholeReadFailure.SourceCapacityExhausted -> ProbeRefusal(PagesErrorCodes.PAGE_BUSY, refusal?.binding)

                is PagesWholeReadFailure.AdmissionRefused,
                is PagesWholeReadFailure.DeadlineExpired,
                is PagesWholeReadFailure.AuthorityUnavailable,
                -> ProbeRefusal(PagesErrorCodes.PAGE_UNAVAILABLE, refusal?.binding)

                else -> refusal
            }
        } catch (e: PagesStreamFailureException) {
            val code =
                when {
                    e.wholeReadFailure is PagesWholeReadFailure.SourceCapacityExhausted -> PagesErrorCodes.PAGE_BUSY
                    e.outcome is ReadOutcome.ProjectedBytesExceeded -> PagesErrorCodes.PAGE_LIMIT_EXCEEDED
                    e.outcome is ReadOutcome.Permanent -> PagesErrorCodes.PAGE_REQUIREMENT_MISSING
                    else -> PagesErrorCodes.PAGE_UNAVAILABLE
                }
            ProbeRefusal(code, null)
        }
    }

    fun compile(
        db: Connection,
        address: DesignAddress,
        operation: DesignOperation,
        origin: BodyOrigin,
        body: ByteArray,
        staged: DesignResolver? = null,
    ): CompileResult {
        val resolver = WorkspaceDesignResolver(address.workspaceId, DesignReferences(db, address.workspaceId), pipelines, staged)
        val context =
            CompileContext(address.workspaceId.toString(), address.kind, operation, origin, limits, resolver, reader, presentation)
        return compiler.compile(body, context)
    }
}

private class WorkspaceDesignResolver(
    private val workspace: UUID,
    private val versions: DesignReferences,
    private val pipelines: PipelineRepository,
    private val staged: DesignResolver?,
) : DesignResolver {
    override fun shape(
        workspaceId: String,
        reference: ObjectReference,
    ): ShapeResolution {
        if (workspaceId != workspace.toString()) return ShapeResolution.NotFound
        val stored =
            versions.named(DesignKind.SHAPE, reference)
                ?: return staged?.shape(workspaceId, reference) ?: ShapeResolution.NotFound
        val pin = DesignPin("shape", stored.head.name, stored.version, stored.status == DesignStatus.RELEASED, stored.digest)
        return ShapeResolution.Resolved(pin, stored.canonical)
    }

    override fun pipeline(
        workspaceId: String,
        reference: ObjectReference,
    ): PipelineResolution {
        if (workspaceId != workspace.toString()) return PipelineResolution.NotFound
        val row = pipelines.findByName(workspace, reference.name) ?: return absentPipeline(workspaceId, reference)
        val fact =
            pipelines
                .findVersionDetail(workspace, row.id, reference.version)
                ?: return absentPipeline(workspaceId, reference)
        return when (fact.status) {
            PipelineVersionStatus.DISCARDED -> {
                PipelineResolution.NotFound
            }

            else -> {
                val released = fact.status == PipelineVersionStatus.RELEASED
                PipelineResolution.Resolved(DesignPin("pipeline", row.name, fact.version, released, fact.bodyHash))
            }
        }
    }

    private fun absentPipeline(
        workspaceId: String,
        reference: ObjectReference,
    ): PipelineResolution = staged?.pipeline(workspaceId, reference) ?: PipelineResolution.NotFound
}
