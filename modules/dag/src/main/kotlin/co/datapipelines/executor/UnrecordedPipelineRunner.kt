package co.datapipelines.executor

import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineNodeRef
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.staging.StagingMemoryLimitException
import co.datapipelines.typesystem.LogicalType
import co.datapipelines.typesystem.ParameterWireEncoder
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.NullNode
import kotlinx.coroutines.CancellationException
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

/**
 * Unrecorded recursive [UnrecordedSubPipelineRunner] for DP Pages (#1352, P6 A3).
 *
 * Executes pinned `RELEASED` child pipelines through [PipelineExecutor.executeUnrecorded] with zero
 * execution-history rows, zero event writes, zero Redis operations, and zero per-user slot charges.
 * Propagates workspace, site, purpose, approved sources, pinned hashes, template pins, cancellation,
 * admission checks, capacity-exhaustion callback, and the common monotonic deadline recursively.
 */
class UnrecordedPipelineRunner(
    private val pipelines: PipelineRepository,
    private val maxCompositionDepth: Int,
    private val executorFactory: (UUID) -> PipelineExecutor,
    private val deserializer: PipelineDeserializer = PipelineDeserializer(),
) : UnrecordedSubPipelineRunner {
    @Suppress("ThrowsCount")
    override suspend fun run(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
    ): NodeResult {
        val startedAt = Instant.now()
        val unrecorded =
            ctx.unrecorded
                ?: throw UnrecordedExecutionException.BindingDefect(
                    PipelineErrorCodes.Node.CHILD_EXECUTION_FAILED,
                    "Unrecorded pipeline runner invoked without unrecorded execution context",
                )
        checkPreconditions(unrecorded)
        val ref =
            node.pipeline
                ?: throw UnrecordedExecutionException.BindingDefect(
                    PipelineErrorCodes.Node.CHILD_EXECUTION_FAILED,
                    "PIPELINE node '${node.id}' carries no pipeline reference",
                )
        checkDepth(node, ctx.compositionDepth + PARENT_AND_CHILD)

        val loaded = loadReleasedChild(node, ref, ctx.workspaceId)
        ctx.requirePinnedBodyHash?.invoke(loaded.pipelineId, ref.version, loaded.bodyHash)
        ctx.pipelineAdmission?.invoke(loaded.pipeline, loaded.pipelineId, ref.version)

        val inputs = resolveParameters(node, loaded.pipeline, ctx)
        val outcome = SinkOutcome()
        val childSink = sinkFor(node, ctx, outcome)
        val childRequest =
            UnrecordedExecuteRequest(
                pipelineId = loaded.pipelineId,
                pipelineVersion = ref.version,
                pipeline = loaded.pipeline,
                workspaceId = ctx.workspaceId,
                site = unrecorded.site,
                purpose = unrecorded.purpose,
                approvedSources = unrecorded.approvedSources,
                parameters = inputs,
                directSink = childSink,
                deadlineNanos = unrecorded.deadlineNanos,
                admitted = unrecorded.admitted,
                cancelled = unrecorded.cancelled,
                templatePins = ctx.templatePins,
                requirePinnedBodyHash = ctx.requirePinnedBodyHash,
                pipelineAdmission = ctx.pipelineAdmission,
                compositionDepth = ctx.compositionDepth + 1,
                correlationId = ctx.correlationId,
                unrecordedSubPipelineRunner = this,
                onCapacityExhausted = unrecorded.onCapacityExhausted,
                maxSourceBytes = unrecorded.maxSourceBytes,
                nanoClock = unrecorded.nanoClock,
            )

        executeChild(node, ctx.workspaceId, childRequest)
        ensureOutputDelivered(node, outcome)
        return NodeResult.of(nodeId = node.id, rowsOut = outcome.rowsOut, startedAt = startedAt)
    }

    private fun checkPreconditions(unrecorded: UnrecordedNodeContext) = unrecorded.requireActive()

    private fun checkDepth(
        node: ExecutableNode,
        childDepth: Int,
    ) {
        if (childDepth > maxCompositionDepth) {
            throw UnrecordedExecutionException.BindingDefect(
                PipelineErrorCodes.Node.COMPOSITION_DEPTH_EXCEEDED,
                "PIPELINE node '${node.id}' exceeds maximum composition depth $maxCompositionDepth",
            )
        }
    }

    private data class LoadedChild(
        val pipelineId: UUID,
        val pipeline: Pipeline,
        val bodyHash: String,
    )

    @Suppress("ThrowsCount")
    private fun loadReleasedChild(
        node: ExecutableNode,
        ref: PipelineNodeRef,
        workspaceId: UUID,
    ): LoadedChild {
        val record =
            pipelines.findByNameAnyStatus(workspaceId, ref.name)
                ?: throw UnrecordedExecutionException.BindingDefect(
                    PipelineErrorCodes.Node.CHILD_EXECUTION_FAILED,
                    "Pinned child pipeline for node '${node.id}' is not in the workspace",
                )
        val snapshot =
            pipelines.findExecutionSnapshot(workspaceId, record.id, ref.version)
                ?: throw UnrecordedExecutionException.BindingDefect(
                    PipelineErrorCodes.Node.CHILD_EXECUTION_FAILED,
                    "Pinned child pipeline version for node '${node.id}' is not in the workspace",
                )
        if (snapshot.status != PipelineVersionStatus.RELEASED) {
            throw UnrecordedExecutionException.BindingDefect(
                PipelineErrorCodes.Node.CHILD_EXECUTION_FAILED,
                "Pinned child pipeline for node '${node.id}' is not RELEASED",
            )
        }
        return LoadedChild(record.id, deserializer.readOrThrow(snapshot.bodyJson), snapshot.bodyHash)
    }

    @Suppress("TooGenericExceptionCaught", "ThrowsCount")
    private suspend fun executeChild(
        node: ExecutableNode,
        workspaceId: UUID,
        request: UnrecordedExecuteRequest,
    ) {
        try {
            executorFactory(workspaceId).executeUnrecorded(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnrecordedExecutionException) {
            throw e
        } catch (e: Exception) {
            throw UnrecordedExecutionException.BindingDefect(
                PipelineErrorCodes.Node.CHILD_EXECUTION_FAILED,
                "Child pipeline execution failed at node '${node.id}'",
                e,
            )
        }
    }

    private fun sinkFor(
        node: ExecutableNode,
        ctx: NodeExecutionContext,
        outcome: SinkOutcome,
    ): DirectResultSink =
        when (val output = node.output) {
            null, NodeOutput.Discard -> {
                DirectResultSink { _, _ -> }
            }

            is NodeOutput.Tempdb -> {
                DirectResultSink { schema, rows ->
                    val op = ctx.operations.observerFor(node.id)
                    val staged = ctx.staging.stageRows(output.table, schema, rows, StagingObserverBridge(node.id, op, ctx.nodeProgress))
                    ctx.warnings.addAll(staged.warnings)
                    checkStagingBudget(ctx)
                    outcome.rowsOut = staged.rowsStaged
                    outcome.delivered = true
                }
            }

            NodeOutput.Caller -> {
                val upstream =
                    ctx.directSink
                        ?: throw UnrecordedExecutionException.BindingDefect(
                            PipelineErrorCodes.Node.CHILD_EXECUTION_FAILED,
                            "Unrecorded caller PIPELINE node '${node.id}' has no upstream DirectResultSink",
                        )
                DirectResultSink { schema, rows ->
                    var count = 0L
                    upstream.accept(schema, rows.onEach { count++ })
                    outcome.rowsOut = count
                    outcome.delivered = true
                }
            }

            is NodeOutput.Datasource -> {
                throw UnrecordedExecutionException.BindingDefect(
                    PipelineErrorCodes.Endpoint.PIPELINE_NOT_READONLY,
                    "Pages child PIPELINE node '${node.id}' cannot write to a datasource",
                )
            }
        }

    private fun ensureOutputDelivered(
        node: ExecutableNode,
        outcome: SinkOutcome,
    ) {
        val output = node.output ?: return
        if (output == NodeOutput.Discard || outcome.delivered) return
        throw UnrecordedExecutionException.BindingDefect(
            PipelineErrorCodes.Node.CHILD_EXECUTION_FAILED,
            "Child pipeline for node '${node.id}' did not deliver its declared output",
        )
    }

    private suspend fun checkStagingBudget(ctx: NodeExecutionContext) {
        val usedBytes = ctx.staging.stats().memoryUsedBytes
        if (usedBytes / BYTES_PER_KB > ctx.stagingMaxMemoryMb * KB_PER_MB) {
            throw StagingMemoryLimitException(usedBytes, ctx.stagingMaxMemoryMb)
        }
    }

    private fun resolveParameters(
        node: ExecutableNode,
        child: Pipeline,
        ctx: NodeExecutionContext,
    ): Map<String, JsonNode> {
        val childOutputKeys = child.calculatorOutputs() + child.callerScriptKeys().associateWith { null }
        return node.parameters.orEmpty().mapValues { (key, value) ->
            val refMatch =
                value.takeIf { it.isTextual }?.asText()?.let(PARAMETER_REFERENCE::matchEntire)
                    ?: return@mapValues value
            val targetType = targetType(node, child, key, childOutputKeys)
            val resolved = ctx.values[refMatch.groupValues[1]]
            encodeChildArgument(node, key, targetType, resolved)
        }
    }

    private fun targetType(
        node: ExecutableNode,
        child: Pipeline,
        key: String,
        childOutputKeys: Map<String, LogicalType?>,
    ): LogicalType? {
        child.parameters[key]?.let { return it.type }
        if (key in childOutputKeys) return childOutputKeys.getValue(key)
        throw UnrecordedExecutionException.BindingDefect(
            PipelineErrorCodes.Node.CHILD_EXECUTION_FAILED,
            "PIPELINE node '${node.id}' supplies undeclared child parameter '$key'",
        )
    }

    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private fun encodeChildArgument(
        node: ExecutableNode,
        key: String,
        targetType: LogicalType?,
        resolved: Any?,
    ): JsonNode {
        if (targetType == null) return encodeScalar(node, key, resolved)
        return try {
            ParameterWireEncoder.encode(targetType, resolved)
        } catch (e: ClassCastException) {
            throw UnrecordedExecutionException.BindingDefect(
                PipelineErrorCodes.Node.CHILD_EXECUTION_FAILED,
                "PIPELINE node '${node.id}' mapped incompatible value type onto child parameter '$key'",
            )
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun encodeScalar(
        node: ExecutableNode,
        key: String,
        value: Any?,
    ): JsonNode =
        when (value) {
            null -> {
                NullNode.instance
            }

            is Int -> {
                ParameterWireEncoder.encode(LogicalType.INTEGER, value)
            }

            is BigInteger -> {
                ParameterWireEncoder.encode(LogicalType.BIGINTEGER, value)
            }

            is BigDecimal -> {
                ParameterWireEncoder.encode(LogicalType.DECIMAL, value)
            }

            is Boolean -> {
                ParameterWireEncoder.encode(LogicalType.BOOLEAN, value)
            }

            is String -> {
                ParameterWireEncoder.encode(LogicalType.STRING, value)
            }

            is ByteArray -> {
                ParameterWireEncoder.encode(LogicalType.BINARY, value)
            }

            is LocalDate -> {
                ParameterWireEncoder.encode(LogicalType.DATE, value)
            }

            is LocalTime -> {
                ParameterWireEncoder.encode(LogicalType.TIME, value)
            }

            is Instant -> {
                ParameterWireEncoder.encode(LogicalType.TIMESTAMP, value)
            }

            else -> {
                throw UnrecordedExecutionException.BindingDefect(
                    PipelineErrorCodes.Node.CHILD_EXECUTION_FAILED,
                    "PIPELINE node '${node.id}' mapped non-scalar value onto child parameter '$key'",
                )
            }
        }

    private class SinkOutcome {
        var rowsOut: Long = 0
        var delivered: Boolean = false
    }

    private companion object {
        const val PARENT_AND_CHILD = 2
        const val BYTES_PER_KB = 1024L
        const val KB_PER_MB = 1024L
        val PARAMETER_REFERENCE = Regex("^\\$\\{([a-z][a-z0-9_]*)}$")
    }
}
