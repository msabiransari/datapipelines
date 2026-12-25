package co.datapipelines.config

import co.datapipelines.web.config.ResultRetentionBounds
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.core.env.Environment
import java.time.Instant
import java.util.UUID

/**
 * Raw snapshot of `datapipelines.result.*` retention policy keys lifted from [Environment]
 * so malformed numbers, missing map leaves, overflow, and invalid keys produce named §7
 * startup violations instead of opaque binder exceptions (#1287).
 */
internal data class ResultRetentionSnapshot(
    val maxSizeBytes: String? = null,
    val extendedEnabled: String? = null,
    val retention: Map<String, String?> = emptyMap(),
    val workspaceBudgets: Map<String, Map<String, String?>> = emptyMap(),
    val retentionBindings: Map<String, Map<String, Map<String, Any?>>> = emptyMap(),
)

/** Startup validation rules for `datapipelines.result.*` retention profiles, budgets, and bindings (#1287). */
internal object ResultRetentionRules {
    fun snapshot(environment: Environment): ResultRetentionSnapshot {
        val binder = Binder.get(environment)
        val rawRetention =
            binder
                .bind("datapipelines.result.retention", Bindable.mapOf(String::class.java, String::class.java))
                .orElseGet { emptyMap() }
        val rawBudgets =
            binder
                .bind("datapipelines.result.workspace-budgets", Bindable.mapOf(String::class.java, Map::class.java))
                .orElseGet { emptyMap() }
                .mapValues { (_, v) -> stringMap(v) }
        val rawBindings =
            binder
                .bind("datapipelines.result.retention-bindings", Bindable.mapOf(String::class.java, Map::class.java))
                .orElseGet { emptyMap() }
                .mapValues { (_, pipelines) ->
                    nestedBindingMap(pipelines)
                }
        return ResultRetentionSnapshot(
            maxSizeBytes = environment.getProperty("datapipelines.result.max-size-bytes"),
            extendedEnabled = environment.getProperty("datapipelines.result.extended-enabled"),
            retention = rawRetention,
            workspaceBudgets = rawBudgets,
            retentionBindings = rawBindings,
        )
    }

    /** §3.5 / §7 (#1287) — retention durations, extended opt-in, workspace budgets, and retention bindings. */
    fun checkResultRetention(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) {
        val raw = snapshot.resultRetention
        validateMaxSizeBudgetOverflow(raw.maxSizeBytes, violations)
        validateExtendedEnabled(raw.extendedEnabled, violations)
        validateDurations(raw.retention, violations)
        validateWorkspaceBudgets(raw.workspaceBudgets, violations)
        validateRetentionBindings(raw.retentionBindings, violations)
    }

    private fun validateMaxSizeBudgetOverflow(
        rawMaxSize: String?,
        violations: MutableList<String>,
    ) {
        if (rawMaxSize.isNullOrBlank()) return
        val maxSize = rawMaxSize.trim().toLongOrNull()
        if (maxSize == null || maxSize <= 0L) {
            violations += "datapipelines.result.max-size-bytes must be a positive 64-bit integer."
        } else if (maxSize > Long.MAX_VALUE / ResultRetentionBounds.DEFAULT_WORKSPACE_BUDGET_MULTIPLIER) {
            violations +=
                "datapipelines.result.max-size-bytes ($maxSize) overflows the default workspace byte budget (4x cap)."
        }
    }

    private fun validateExtendedEnabled(
        raw: String?,
        violations: MutableList<String>,
    ) {
        if (raw == null) return
        val trimmed = raw.trim().lowercase()
        if (trimmed != "true" && trimmed != "false") {
            violations += "datapipelines.result.extended-enabled must be a boolean ('true' or 'false')."
        }
    }

    private fun validateDurations(
        raw: Map<String, String?>,
        violations: MutableList<String>,
    ) {
        violations += ResultRetentionBounds.validateRawDurations(raw)
    }

    private fun validateWorkspaceBudgets(
        rawBudgets: Map<String, Map<String, String?>>,
        violations: MutableList<String>,
    ) {
        rawBudgets.forEach { (key, leaves) ->
            val prefix = "datapipelines.result.workspace-budgets.$key"
            if (!ResultRetentionBounds.isValidWorkspaceKey(key)) {
                violations += "$prefix key must be 'default' or a workspace UUID."
            }
            val maxBytes = leaf(leaves, "max-bytes", "maxBytes")?.trim()?.toLongOrNull()
            val maxFills = leaf(leaves, "max-concurrent-fills", "maxConcurrentFills")?.trim()?.toIntOrNull()
            val maxResults = leaf(leaves, "max-results", "maxResults")?.trim()?.toIntOrNull()
            if (maxBytes == null || maxBytes <= 0L) {
                violations += "$prefix.max-bytes is required and must be a positive 64-bit integer."
            }
            if (maxFills == null || maxFills <= 0) {
                violations += "$prefix.max-concurrent-fills is required and must be a positive 32-bit integer."
            }
            if (maxResults == null || maxResults <= 0) {
                violations += "$prefix.max-results is required and must be a positive 32-bit integer."
            }
        }
    }

    private fun validateRetentionBindings(
        rawBindings: Map<String, Map<String, Map<String, Any?>>>,
        violations: MutableList<String>,
    ) {
        rawBindings.forEach { (workspaceKey, pipelines) ->
            if (runCatching { UUID.fromString(workspaceKey) }.isFailure) {
                violations += "datapipelines.result.retention-bindings.[$workspaceKey] key must be a workspace UUID."
            }
            if (pipelines.isEmpty()) {
                violations += "datapipelines.result.retention-bindings.[$workspaceKey] must declare at least one pipeline entry."
            }
            pipelines.forEach { (pipelineName, entry) ->
                validateSingleBinding(workspaceKey, pipelineName, entry, violations)
            }
        }
    }

    private fun validateSingleBinding(
        workspaceKey: String,
        pipelineName: String,
        entry: Map<String, Any?>,
        violations: MutableList<String>,
    ) {
        val prefix = "datapipelines.result.retention-bindings.[$workspaceKey].[$pipelineName]"
        if (pipelineName.isBlank()) violations += "$prefix pipeline name must be nonblank."
        val dataClass = anyLeaf(entry, "data-class", "dataClass")?.toString()?.trim()
        if (dataClass.isNullOrEmpty()) violations += "$prefix.data-class is required and must be nonblank."
        val profiles = extractStringList(anyLeaf(entry, "allowed-profiles", "allowedProfiles"))
        if (profiles.isEmpty()) {
            violations += "$prefix.allowed-profiles is required and must be a nonempty list of uppercase profile names."
        } else {
            val bad = profiles.filterNot { ResultRetentionBounds.isValidWireProfile(it) }
            if (bad.isNotEmpty()) {
                violations +=
                    "$prefix.allowed-profiles contains unsupported or wrong-case profile name(s); " +
                    "allowed: ${ResultRetentionBounds.WIRE_PROFILE_NAMES}."
            }
        }
        val bodyHash = anyLeaf(entry, "body-hash", "bodyHash")
        if (bodyHash != null && bodyHash.toString().isBlank()) {
            violations += "$prefix.body-hash must be nonblank when supplied."
        }
        val expiresAt = anyLeaf(entry, "expires-at", "expiresAt")?.toString()?.trim()
        if (expiresAt != null && runCatching { Instant.parse(expiresAt) }.isFailure) {
            violations += "$prefix.expires-at must be an ISO-8601 UTC instant."
        }
    }

    private fun leaf(
        map: Map<String, String?>,
        kebab: String,
        camel: String,
    ): String? = map[kebab] ?: map[camel]

    private fun anyLeaf(
        map: Map<String, Any?>,
        kebab: String,
        camel: String,
    ): Any? = map[kebab] ?: map[camel]

    private fun stringMap(raw: Map<*, *>): Map<String, String?> = raw.entries.associate { (k, v) -> k.toString() to v?.toString() }

    private fun nestedBindingMap(raw: Map<*, *>): Map<String, Map<String, Any?>> =
        raw.entries.associate { (pipelineKey, bindingValue) ->
            val map = (bindingValue as? Map<*, *>)?.entries?.associate { (k, v) -> k.toString() to v } ?: emptyMap()
            pipelineKey.toString() to map
        }

    private fun extractStringList(raw: Any?): List<String> =
        when (raw) {
            null -> {
                emptyList()
            }

            is Collection<*> -> {
                raw.mapNotNull { it?.toString()?.trim() }.filter { it.isNotEmpty() }
            }

            is Map<*, *> -> {
                raw.values.mapNotNull { it?.toString()?.trim() }.filter { it.isNotEmpty() }
            }

            else -> {
                raw
                    .toString()
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
            }
        }
}
