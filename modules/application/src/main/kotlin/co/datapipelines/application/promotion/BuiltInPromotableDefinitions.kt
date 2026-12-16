package co.datapipelines.application.promotion

import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.dependencies.CodecLimits
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PointerState
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StoredObjectSummary
import co.datapipelines.dependencies.StoredReleaseSummary
import co.datapipelines.parameters.ParameterSetBody
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.pipeline.release.StoredReleaseVersion
import co.datapipelines.templates.Template
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.VisualizationBody
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.io.IOException
import java.time.Instant
import java.util.UUID

/**
 * Optional write-side hooks supplied by `:modules:web`'s per-family adapters so `:modules:application` stays free of
 * web-layer import/validation services while [StandardVersionedAdapter] executes full save semantics when wired.
 */
data class FamilySaveHooks<T : Any>(
    val validate: (OwnerScope, T) -> Unit = { _, _ -> },
    val precheckAbsent: (OwnerScope, List<T>, UUID) -> List<Any?> = { _, absent, _ -> absent.map { null } },
    val lockForSave: (OwnerScope, Collection<ScopedObjectKey>) -> Unit = { _, _ -> },
    val insertImmutable: (SaveContext, T, String) -> Boolean = { _, _, _ ->
        throw UnsupportedOperationException("write hooks are supplied by the web promotion adapter")
    },
    val setPointerIfNone: (OwnerScope, ScopedObjectKey, Int) -> Boolean = { _, _, _ -> false },
)

/** Immutable released definition for `template` (rank 1): carries script blocks in hash and `implements` sidecar outside hash. */
data class TemplateReleasedDef(
    val template: Template,
)

/** Immutable released definition for `parameter_set` (rank 2). */
data class ParameterSetReleasedDef(
    val id: UUID,
    val name: String,
    val displayName: String,
    val version: Int,
    val bodyHash: String,
    val releasedAt: Instant?,
    val body: ParameterSetBody,
)

/** Immutable released definition for `pipeline` (rank 3): carries `caller_output` sidecar separately from legacy hash. */
data class PipelineReleasedDef(
    val id: UUID,
    val name: String,
    val displayName: String,
    val version: Int,
    val bodyHash: String,
    val releasedAt: Instant?,
    val bodyJson: String,
    val callerOutputJson: String?,
)

/** Immutable released definition for `visualization` (rank 4). */
data class VisualizationReleasedDef(
    val id: UUID,
    val name: String,
    val displayName: String,
    val version: Int,
    val bodyHash: String,
    val releasedAt: Instant?,
    val body: VisualizationBody,
)

/** Immutable released definition for `dashboard` (rank 5). */
data class DashboardReleasedDef(
    val id: UUID,
    val name: String,
    val displayName: String,
    val version: Int,
    val bodyHash: String,
    val releasedAt: Instant?,
    val body: DashboardBody,
)

/** Immutable released definition for `api_endpoint` (rank 6): route identity `(path, method)` with exact pipeline pin. */
data class EndpointReleasedDef(
    val path: String,
    val method: EndpointMethod,
    val version: Int,
    val bodyHash: String,
    val body: EndpointVersionBody,
)

internal object PromotionCodecSupport {
    val MAPPER = PipelineJson.objectMapper()

    fun requireWorkspace(scope: OwnerScope): UUID =
        when (scope) {
            is OwnerScope.Workspace -> scope.workspaceId
            OwnerScope.Deployment -> throw IllegalArgumentException("workspace-scoped family requires OwnerScope.Workspace")
        }

    fun requireFormat1(
        family: FamilyKey,
        formatVersion: Int,
    ) {
        require(formatVersion == 1) { "unsupported format version $formatVersion for family '$family' (supported: [1])" }
    }

    fun decodeBoundedObject(
        bytes: ByteArray,
        limits: CodecLimits,
        allowedFields: Set<String>? = null,
    ): ObjectNode {
        require(bytes.isNotEmpty()) { "encoded payload must not be empty" }
        require(bytes.size <= limits.maxBytes) {
            "encoded payload (${bytes.size} bytes) exceeds codec limit (${limits.maxBytes} bytes)"
        }
        val tree =
            try {
                MAPPER.readTree(bytes)
            } catch (e: JsonProcessingException) {
                throw IllegalArgumentException("malformed JSON payload: ${e.message}", e)
            } catch (e: IOException) {
                throw IllegalArgumentException("malformed JSON payload: ${e.message}", e)
            }
        require(tree != null && tree.isObject) { "encoded payload root must be a JSON object" }
        checkDepth(tree, 1, limits.maxDepth)
        val obj = tree as ObjectNode
        if (allowedFields != null) {
            val unknown =
                obj
                    .fieldNames()
                    .asSequence()
                    .filter { it !in allowedFields }
                    .toList()
            require(unknown.isEmpty()) { "undeclared payload fields rejected: ${unknown.sorted().joinToString()}" }
        }
        return obj
    }

    private fun checkDepth(
        node: JsonNode,
        depth: Int,
        maxDepth: Int,
    ) {
        require(depth <= maxDepth) { "payload JSON nesting depth exceeds limit ($maxDepth)" }
        if (node.isObject || node.isArray) {
            for (child in node) {
                checkDepth(child, depth + 1, maxDepth)
            }
        }
    }

    fun toSummary(
        family: FamilyKey,
        scope: OwnerScope,
        row: StoredReleaseRow,
    ): StoredObjectSummary =
        StoredObjectSummary(
            family = family,
            key = ScopedObjectKey(scope, LogicalObjectKey(row.keyComponents)),
            legacyId = row.id,
            name = row.name,
            displayName = row.displayName ?: row.name,
            newestVersion = row.newestVersion,
            newestHash = row.newestHash,
            pointer = PointerState.fromWire(row.pointer),
            currentVersion = row.currentVersion,
        )

    fun toReleaseSummary(row: StoredReleaseVersion): StoredReleaseSummary = StoredReleaseSummary(row.version, row.bodyHash, row.name)

    fun uuidOrNull(key: ScopedObjectKey): UUID? {
        if (key.key.components.size != 1) return null
        val text = key.key.components.first()
        return runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text }
    }
}
