package co.datapipelines.pipeline

import co.datapipelines.typesystem.StagingEngine
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonNode

/**
 * Named result-retention profiles (pipeline-contract §5.4, #1287).
 *
 * Case-sensitive uppercase wire names. Operators bind durations and policies locally under
 * `datapipelines.result.retention.*` — only the profile name travels with a pipeline definition.
 */
enum class ResultRetentionProfile(
    val wire: String,
) {
    SHORT("SHORT"),
    STANDARD("STANDARD"),
    LONG("LONG"),
    EXTENDED("EXTENDED"),
    ;

    companion object {
        val WIRE_VALUES: List<String> = entries.map { it.wire }

        /** Strict case-sensitive wire lookup; returns null for any unknown or wrong-case spelling. */
        fun fromWireOrNull(raw: String?): ResultRetentionProfile? = entries.firstOrNull { it.wire == raw }
    }
}

/**
 * Pipeline-level result reuse and retention declaration (`settings.result`, pipeline-contract §5.4, #1287).
 *
 * Absence of [retention] is distinct from explicit [ResultRetentionProfile.SHORT] through parsing,
 * canonical serialization, hashing, persistence, UI, MCP, import and promotion.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class ResultSettings(
    @field:JsonProperty("cache") @get:JsonProperty("cache") @param:JsonProperty("cache")
    val cache: Boolean? = null,
    @field:JsonProperty("retention") @get:JsonProperty("retention") @param:JsonProperty("retention")
    val retention: ResultRetentionProfile? = null,
) {
    /** True only when `cache: true` was declared. */
    @get:JsonIgnore
    val cacheEnabled: Boolean
        get() = cache == true

    /** True when the pipeline controls retention (either `cache: true` or an explicit `retention` profile). */
    @get:JsonIgnore
    val isPolicyControlled: Boolean
        get() = cacheEnabled || retention != null

    /** Effective retention profile when policy-controlled (`SHORT` when `cache: true` omits `retention`), else null. */
    @get:JsonIgnore
    val effectiveProfile: ResultRetentionProfile?
        get() = retention ?: if (cacheEnabled) ResultRetentionProfile.SHORT else null

    /**
     * Canonical projection for storage and hashing:
     * - `{}` / `{"cache":false}` → `null` (omitted)
     * - `{"cache":false,"retention":"X"}` → `{"retention":"X"}`
     * - `{"cache":true}` → `{"cache":true}` (absent retention stays absent)
     * - `{"cache":true,"retention":"X"}` → unchanged
     */
    fun canonicalOrNull(): ResultSettings? =
        when {
            cache == true -> ResultSettings(cache = true, retention = retention)
            retention != null -> ResultSettings(cache = null, retention = retention)
            else -> null
        }

    companion object {
        val ALLOWED_KEYS: List<String> = listOf("cache", "retention")
    }
}

/**
 * Pipeline-level execution settings (pipeline-contract §5).
 *
 * Settings travel with the pipeline across environments (§5.2): the staging *engine choice*
 * is a property of the pipeline, while the connections it reaches are per-environment
 * config. Everything under §5.5 (parallelism, timeouts, cache sizes, default output format)
 * is deliberately out of scope for v1 and is not modelled here — an unknown settings key is
 * ignored on read (`ignoreUnknown`) so a v1.1 addition is not a breaking change.
 *
 * `NON_NULL` inclusion (156): [queryTimeoutSeconds] and [result] are absent on most pipelines, and
 * the mapper carries no mapper-wide null-omission default ([PipelineJson] KDoc) — without this
 * annotation an absent setting would serialize as null, moving every existing pipeline's body hash
 * the moment this field existed. [tempdb] is unaffected: it is never null.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
data class PipelineSettings(
    @field:JsonProperty("tempdb") @get:JsonProperty("tempdb") @param:JsonProperty("tempdb")
    val tempdb: TempdbSettings = TempdbSettings(),
    /**
     * pipeline-contract §5.3 (156, #2) — the default SQL statement timeout, in seconds, for
     * every DQL/DML/DDL node in this pipeline that declares no `node.settings.query_timeout_seconds`
     * of its own. Overrides a datasource's `query_timeout_seconds` and the operator's per-dialect
     * / application default; overridden itself by a node's own setting.
     *
     * Nullable with a null default: an absent pipeline falls all the way through to the
     * datasource/dialect/application tiers, exactly as before this field existed — the same
     * body-hash-neutral reasoning as [NodeSettings.timeoutSeconds]'s KDoc gives.
     */
    @field:JsonProperty("query_timeout_seconds") @get:JsonProperty("query_timeout_seconds") @param:JsonProperty("query_timeout_seconds")
    val queryTimeoutSeconds: Int? = null,
    /**
     * pipeline-contract §5.4 (#1287) — optional result reuse and retention declaration.
     * Always canonicalized via [ResultSettings.canonicalOrNull] on deserialization and serialization.
     */
    @field:JsonIgnore @get:JsonIgnore
    val result: ResultSettings? = null,
) {
    /** Canonical wire view of [result]: omitted when absent or `{}`/`{"cache":false}`. */
    @get:JsonProperty("result")
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    internal val canonicalResult: ResultSettings?
        get() = result?.canonicalOrNull()

    fun canonicalized(): PipelineSettings = copy(result = result?.canonicalOrNull())

    companion object {
        @JvmStatic
        @JsonCreator
        fun fromJson(
            @JsonProperty("tempdb") tempdb: TempdbSettings? = null,
            @JsonProperty("query_timeout_seconds") queryTimeoutSeconds: Int? = null,
            @JsonProperty("result") result: ResultSettings? = null,
        ): PipelineSettings =
            PipelineSettings(
                tempdb = tempdb ?: TempdbSettings(),
                queryTimeoutSeconds = queryTimeoutSeconds,
                result = result?.canonicalOrNull(),
            )
    }
}

/**
 * Staging-engine configuration (§5.1).
 *
 * Omitting `settings.tempdb` entirely defaults to H2 with default config — which is why
 * both fields carry defaults rather than being nullable: "absent" and "explicitly H2 with
 * no config" are the same pipeline, and modelling them differently would give the executor
 * two states to handle where the spec defines one.
 *
 * `config` keys are engine-specific; for both H2 and DuckDB the only valid key is
 * [MAX_MEMORY_MB_KEY] (§12.8 `tempdb_config_invalid`). Values stay as [JsonNode] so the
 * validator can check the declared JSON type, not a Jackson-coerced approximation of it.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class TempdbSettings(
    @field:JsonProperty("engine") @get:JsonProperty("engine") @param:JsonProperty("engine")
    val engine: StagingEngine = StagingEngine.H2,
    @field:JsonProperty("config") @get:JsonProperty("config") @param:JsonProperty("config")
    val config: Map<String, JsonNode> = emptyMap(),
) {
    /**
     * The declared per-execution memory ceiling in MB, or null when the pipeline does not
     * override it.
     *
     * Per D6, a present value takes precedence over the global
     * `datapipelines.staging.h2.max-memory-mb`; absent means "use the global". The executor clamps
     * it to that global on either engine; on DuckDB the engine's own `memory_limit`
     * (`datapipelines.lake.admission.staging-memory-limit`, locked before any author SQL runs) is a
     * second ceiling no pipeline value can raise (staging.md §8.5).
     */
    @get:JsonIgnore
    val maxMemoryMb: Int?
        get() = config[MAX_MEMORY_MB_KEY]?.takeIf { it.isIntegralNumber }?.asInt()

    companion object {
        /** The only `config` key either engine accepts (§5.1). */
        const val MAX_MEMORY_MB_KEY = "max_memory_mb"

        /** Valid `config` keys per engine — the §12.8 `tempdb_config_invalid` check reads this. */
        val ALLOWED_CONFIG_KEYS: Map<StagingEngine, Set<String>> =
            mapOf(
                StagingEngine.H2 to setOf(MAX_MEMORY_MB_KEY),
                StagingEngine.DUCKDB to setOf(MAX_MEMORY_MB_KEY),
            )
    }
}
