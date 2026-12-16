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
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.parameters.ParameterSetBody
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.pipeline.release.StoredReleaseVersion
import co.datapipelines.templates.Template
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.VisualizationBody
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonMappingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.UUID

/**
 * The write-side hooks of one built-in family, supplied by `:modules:web`'s per-family adapters so `:modules:application`
 * stays free of web-layer import/validation services while [StandardVersionedAdapter] executes full save semantics.
 *
 * Every hook is required: a family wired without one does not compile. [readOnlyForUnitTest] is the one explicit
 * read-only form, marked [usableForSave] `false`, which a production registry assembly refuses at startup.
 */
data class FamilySaveHooks<T : Any>(
    val validate: (OwnerScope, T) -> Unit,
    val precheckAbsent: (OwnerScope, List<T>, UUID) -> List<Any?>,
    val lockForSave: (OwnerScope, Collection<ScopedObjectKey>) -> Unit,
    val insertImmutable: (SaveContext, T, String) -> Boolean,
    val setPointerIfNone: (OwnerScope, ScopedObjectKey, Int) -> Boolean,
    val usableForSave: Boolean = true,
) {
    companion object {
        /** Read-only hooks for codec and inventory reads that never persist; any save through them fails loudly. */
        fun <T : Any> readOnlyForUnitTest(): FamilySaveHooks<T> =
            FamilySaveHooks(
                validate = { _, _ -> refuse() },
                precheckAbsent = { _, _, _ -> refuse() },
                lockForSave = { _, _ -> refuse() },
                insertImmutable = { _, _, _ -> refuse() },
                setPointerIfNone = { _, _, _ -> refuse() },
                usableForSave = false,
            )

        private fun refuse(): Nothing = throw UnsupportedOperationException("this family was assembled read-only: it has no save hooks")
    }
}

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

    /**
     * Admits [bytes] as one JSON object of [family]'s format 1. Size is judged before a parser opens, then depth, duplicate
     * keys, the root's shape and trailing content on the token stream ([StrictJsonAdmission]) — all before any tree is
     * allocated — and the top-level keys against the family's mandatory [allowedFields]. [read] builds the tree of an
     * admitted payload; a family whose digest covers a number's exact text passes [PromotionPayloadJson.read].
     */
    fun decodeBoundedObject(
        bytes: ByteArray,
        limits: CodecLimits,
        allowedFields: Set<String>,
        read: (ByteArray) -> ObjectNode = { MAPPER.readTree(it) as ObjectNode },
    ): ObjectNode {
        require(allowedFields.isNotEmpty()) { "a family codec declares its allowed fields" }
        StrictJsonAdmission.admit(bytes, limits)
        val obj = read(bytes)
        rejectUndeclared(obj, allowedFields, "payload")
        return obj
    }

    /** Refuses any key of [obj] outside [allowed]; [where] names the object, never the offending value. */
    fun rejectUndeclared(
        obj: JsonNode,
        allowed: Set<String>,
        where: String,
    ) {
        val unknown =
            obj
                .fieldNames()
                .asSequence()
                .filter { it !in allowed }
                .toList()
        require(unknown.isEmpty()) {
            "undeclared $where fields rejected: ${unknown.sorted().take(MAX_ECHOED_FIELDS).joinToString { it.take(MAX_ECHOED_CHARS) }}"
        }
    }

    /**
     * Runs a strict [bind]. A Jackson refusal becomes one that names the path and never the payload's values; a family
     * reader's own validation refusal becomes one that names its code and keeps it as the cause.
     */
    fun <R> binding(
        family: FamilyKey,
        bind: () -> R,
    ): R =
        try {
            bind()
        } catch (e: JsonProcessingException) {
            val path = (e as? JsonMappingException)?.path.orEmpty().joinToString(".") { it.fieldName ?: "[${it.index}]" }
            throw IllegalArgumentException("payload of family '$family' does not bind at '${path.take(MAX_ECHOED_CHARS)}'", e)
        } catch (e: DatapipelinesException) {
            throw IllegalArgumentException("payload of family '$family' is refused by its reader: ${e.code}", e)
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

    /** [rows] as inventory summaries, each counted on [meter]. */
    fun summaries(
        family: FamilyKey,
        scope: OwnerScope,
        rows: List<StoredReleaseRow>,
        meter: WorkMeter,
    ): List<StoredObjectSummary> =
        rows.map {
            meter.unit()
            toSummary(family, scope, it)
        }

    fun toReleaseSummary(row: StoredReleaseVersion): StoredReleaseSummary = StoredReleaseSummary(row.version, row.bodyHash, row.name)

    fun uuidOrNull(key: ScopedObjectKey): UUID? {
        if (key.key.components.size != 1) return null
        val text = key.key.components.first()
        return runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text }
    }

    private const val MAX_ECHOED_FIELDS = 5
    private const val MAX_ECHOED_CHARS = 120
}
