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
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PipelineResolution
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
    ) = ReleaseProbe(reader, projectedBytes = limits.maxProjectedBytes).check(address.workspaceId.toString(), compiled)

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
