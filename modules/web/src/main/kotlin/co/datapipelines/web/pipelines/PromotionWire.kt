package co.datapipelines.web.pipelines

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.fasterxml.jackson.databind.JsonNode

/**
 * Typed envelope v1 wire contract for promotion (rest-api.md §18, versioning §10, #1291 A1).
 *
 * One shared contract for sender and receiver, keyed by registered family wire names and ordered logical
 * identity component arrays rather than fixed six-family arms. Every wire key is pinned explicitly on
 * `@field`, `@get` and `@param` so no naming strategy can rewrite snake_case fields.
 */
object PromotionWire {
    /** Envelope protocol version spoken by this build. */
    const val ENVELOPE_VERSION = 1

    const val VISIBILITY_ELIGIBLE = "eligible"
    const val VISIBILITY_STAGED = "staged"

    const val POINTER_NONE = "none"
    const val POINTER_DRAFT = "draft"
    const val POINTER_RELEASED = "released"

    const val RESULT_ADDED = "added"
    const val RESULT_UNCHANGED = "unchanged"

    const val RECONCILE_RESULT_STOPPED = "stopped"

    /**
     * `GET /api/v1/promotion/inventory?workspace=...` — normal scoped inventory (omits `receipt`).
     *
     * Every registered portable family appears in [families] keyed by its wire key; `LOCAL_ONLY` families
     * are never listed here.
     */
    data class Inventory(
        @field:JsonProperty("envelope_version") @get:JsonProperty("envelope_version") @param:JsonProperty("envelope_version")
        val envelopeVersion: Int = ENVELOPE_VERSION,
        @field:JsonProperty("deployment") @get:JsonProperty("deployment") @param:JsonProperty("deployment")
        val deployment: String,
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        @field:JsonProperty("authoring_enabled") @get:JsonProperty("authoring_enabled") @param:JsonProperty("authoring_enabled")
        val authoringEnabled: Boolean,
        @field:JsonProperty("business_enabled") @get:JsonProperty("business_enabled") @param:JsonProperty("business_enabled")
        val businessEnabled: Boolean = false,
        @field:JsonProperty("datasources") @get:JsonProperty("datasources") @param:JsonProperty("datasources")
        val datasources: List<String> = emptyList(),
        @field:JsonProperty("lake_table_states") @get:JsonProperty("lake_table_states") @param:JsonProperty("lake_table_states")
        val lakeTableStates: Boolean = false,
        @field:JsonProperty("families") @get:JsonProperty("families") @param:JsonProperty("families")
        val families: Map<String, FamilyInventory> = emptyMap(),
    ) {
        fun canAnswerLakeTableStates(): Boolean = lakeTableStates
    }

    /**
     * `GET /api/v1/promotion/inventory?workspace=...&operation_id=...&step_id=...` — uncached peer-bound
     * receipt lookup response. Always writes `receipt` (either the exact committed [StepReceipt] JSON object
     * or JSON `null`).
     */
    data class InventoryLookup(
        @field:JsonProperty("envelope_version") @get:JsonProperty("envelope_version") @param:JsonProperty("envelope_version")
        val envelopeVersion: Int = ENVELOPE_VERSION,
        @field:JsonProperty("deployment") @get:JsonProperty("deployment") @param:JsonProperty("deployment")
        val deployment: String,
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        @field:JsonProperty("authoring_enabled") @get:JsonProperty("authoring_enabled") @param:JsonProperty("authoring_enabled")
        val authoringEnabled: Boolean,
        @field:JsonProperty("business_enabled") @get:JsonProperty("business_enabled") @param:JsonProperty("business_enabled")
        val businessEnabled: Boolean = false,
        @field:JsonProperty("datasources") @get:JsonProperty("datasources") @param:JsonProperty("datasources")
        val datasources: List<String> = emptyList(),
        @field:JsonProperty("lake_table_states") @get:JsonProperty("lake_table_states") @param:JsonProperty("lake_table_states")
        val lakeTableStates: Boolean = false,
        @field:JsonProperty("families") @get:JsonProperty("families") @param:JsonProperty("families")
        val families: Map<String, FamilyInventory> = emptyMap(),
        @field:JsonProperty("receipt") @get:JsonProperty("receipt") @param:JsonProperty("receipt")
        @JsonInclude(JsonInclude.Include.ALWAYS)
        val receipt: JsonNode?,
    ) {
        fun toInventory(): Inventory =
            Inventory(
                envelopeVersion = envelopeVersion,
                deployment = deployment,
                workspace = workspace,
                authoringEnabled = authoringEnabled,
                businessEnabled = businessEnabled,
                datasources = datasources,
                lakeTableStates = lakeTableStates,
                families = families,
            )
    }

    /** One registered portable family's advertisement and exact stored releases in [Inventory.families]. */
    data class FamilyInventory(
        @field:JsonProperty("transfer_classification")
        @get:JsonProperty("transfer_classification")
        @param:JsonProperty("transfer_classification")
        val transferClassification: String = "portable",
        @field:JsonProperty("format_versions") @get:JsonProperty("format_versions") @param:JsonProperty("format_versions")
        val formatVersions: List<Int> = listOf(1),
        @field:JsonProperty("capabilities") @get:JsonProperty("capabilities") @param:JsonProperty("capabilities")
        val capabilities: Map<String, Any?> = emptyMap(),
        @field:JsonProperty("stored_releases") @get:JsonProperty("stored_releases") @param:JsonProperty("stored_releases")
        val storedReleases: List<StoredRelease> = emptyList(),
    )

    /**
     * One exact stored release (eligible or staged) in [FamilyInventory.storedReleases].
     *
     * Draft content and draft version numbers are never exposed; [pointerState] records `"draft"` with
     * [currentVersion] set to `null` when a live pointer currently targets a draft.
     */
    data class StoredRelease(
        @field:JsonProperty("identity") @get:JsonProperty("identity") @param:JsonProperty("identity")
        val identity: List<String>,
        @field:JsonProperty("name") @get:JsonProperty("name") @param:JsonProperty("name")
        val name: String,
        @field:JsonProperty("version") @get:JsonProperty("version") @param:JsonProperty("version")
        val version: Int,
        @field:JsonProperty("body_hash") @get:JsonProperty("body_hash") @param:JsonProperty("body_hash")
        val bodyHash: String,
        @field:JsonProperty("format_version") @get:JsonProperty("format_version") @param:JsonProperty("format_version")
        val formatVersion: Int,
        @field:JsonProperty("visibility") @get:JsonProperty("visibility") @param:JsonProperty("visibility")
        val visibility: String,
        @field:JsonProperty("current_version") @get:JsonProperty("current_version") @param:JsonProperty("current_version")
        @JsonInclude(JsonInclude.Include.ALWAYS)
        val currentVersion: Int?,
        @field:JsonProperty("pointer_state") @get:JsonProperty("pointer_state") @param:JsonProperty("pointer_state")
        val pointerState: String,
    )

    /** `POST /api/v1/promotion/push` — one atomic data step for one registered portable family. */
    data class PushStep(
        @field:JsonProperty("envelope_version") @get:JsonProperty("envelope_version") @param:JsonProperty("envelope_version")
        val envelopeVersion: Int = ENVELOPE_VERSION,
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        @field:JsonProperty("source_env") @get:JsonProperty("source_env") @param:JsonProperty("source_env")
        val sourceEnv: String,
        @field:JsonProperty("operation_id") @get:JsonProperty("operation_id") @param:JsonProperty("operation_id")
        val operationId: String,
        @field:JsonProperty("step_id") @get:JsonProperty("step_id") @param:JsonProperty("step_id")
        val stepId: Int,
        @field:JsonProperty("plan_sha256") @get:JsonProperty("plan_sha256") @param:JsonProperty("plan_sha256")
        val planSha256: String,
        @field:JsonProperty("family") @get:JsonProperty("family") @param:JsonProperty("family")
        val family: String,
        @field:JsonProperty("format_version") @get:JsonProperty("format_version") @param:JsonProperty("format_version")
        val formatVersion: Int,
        @field:JsonProperty("entries") @get:JsonProperty("entries") @param:JsonProperty("entries")
        @field:JsonSetter(contentNulls = Nulls.FAIL)
        @param:JsonSetter(contentNulls = Nulls.FAIL)
        val entries: List<StepEntry>,
        @field:JsonProperty("lake_references") @get:JsonProperty("lake_references") @param:JsonProperty("lake_references")
        @field:JsonSetter(contentNulls = Nulls.FAIL)
        @param:JsonSetter(contentNulls = Nulls.FAIL)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val lakeReferences: List<LakeReference>? = null,
        @field:JsonProperty("stage_required") @get:JsonProperty("stage_required") @param:JsonProperty("stage_required")
        val stageRequired: Boolean = false,
        @field:JsonProperty("payload_sha256") @get:JsonProperty("payload_sha256") @param:JsonProperty("payload_sha256")
        val payloadSha256: String,
        @field:JsonProperty("exposure_stamp") @get:JsonProperty("exposure_stamp") @param:JsonProperty("exposure_stamp")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val exposureStamp: String? = null,
    )

    /** One release entry inside [PushStep.entries]. */
    data class StepEntry(
        @field:JsonProperty("identity") @get:JsonProperty("identity") @param:JsonProperty("identity")
        @field:JsonSetter(contentNulls = Nulls.FAIL)
        @param:JsonSetter(contentNulls = Nulls.FAIL)
        val identity: List<String>,
        @field:JsonProperty("version") @get:JsonProperty("version") @param:JsonProperty("version")
        val version: Int,
        @field:JsonProperty("body_hash") @get:JsonProperty("body_hash") @param:JsonProperty("body_hash")
        val bodyHash: String,
        @field:JsonProperty("payload") @get:JsonProperty("payload") @param:JsonProperty("payload")
        val payload: JsonNode,
        @field:JsonProperty("pins") @get:JsonProperty("pins") @param:JsonProperty("pins")
        @field:JsonSetter(contentNulls = Nulls.FAIL)
        @param:JsonSetter(contentNulls = Nulls.FAIL)
        val pins: List<StepPin>,
    )

    /** One exact dependency pin declared on [StepEntry.pins]. */
    data class StepPin(
        @field:JsonProperty("family") @get:JsonProperty("family") @param:JsonProperty("family")
        val family: String,
        @field:JsonProperty("identity") @get:JsonProperty("identity") @param:JsonProperty("identity")
        @field:JsonSetter(contentNulls = Nulls.FAIL)
        @param:JsonSetter(contentNulls = Nulls.FAIL)
        val identity: List<String>,
        @field:JsonProperty("version") @get:JsonProperty("version") @param:JsonProperty("version")
        val version: Int,
        @field:JsonProperty("body_hash") @get:JsonProperty("body_hash") @param:JsonProperty("body_hash")
        val bodyHash: String,
    )

    /**
     * `POST /api/v1/promotion/push` A3 settlement body (`reconcile_only: true`) carrying exact step identity and
     * digests with no entries; can never save a release.
     */
    data class ReconcileRequest(
        @field:JsonProperty("envelope_version") @get:JsonProperty("envelope_version") @param:JsonProperty("envelope_version")
        val envelopeVersion: Int = ENVELOPE_VERSION,
        @field:JsonProperty("reconcile_only") @get:JsonProperty("reconcile_only") @param:JsonProperty("reconcile_only")
        val reconcileOnly: Boolean = true,
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        @field:JsonProperty("source_env") @get:JsonProperty("source_env") @param:JsonProperty("source_env")
        val sourceEnv: String,
        @field:JsonProperty("operation_id") @get:JsonProperty("operation_id") @param:JsonProperty("operation_id")
        val operationId: String,
        @field:JsonProperty("step_id") @get:JsonProperty("step_id") @param:JsonProperty("step_id")
        val stepId: Int,
        @field:JsonProperty("plan_sha256") @get:JsonProperty("plan_sha256") @param:JsonProperty("plan_sha256")
        val planSha256: String,
        @field:JsonProperty("payload_sha256") @get:JsonProperty("payload_sha256") @param:JsonProperty("payload_sha256")
        val payloadSha256: String,
    )

    /** Terminal A3 settlement answer when no receipt won for the pending step (`result = "stopped"`). */
    data class ReconcileStopped(
        @field:JsonProperty("envelope_version") @get:JsonProperty("envelope_version") @param:JsonProperty("envelope_version")
        val envelopeVersion: Int = ENVELOPE_VERSION,
        @field:JsonProperty("reconcile_only") @get:JsonProperty("reconcile_only") @param:JsonProperty("reconcile_only")
        val reconcileOnly: Boolean = true,
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        @field:JsonProperty("source_env") @get:JsonProperty("source_env") @param:JsonProperty("source_env")
        val sourceEnv: String,
        @field:JsonProperty("operation_id") @get:JsonProperty("operation_id") @param:JsonProperty("operation_id")
        val operationId: String,
        @field:JsonProperty("step_id") @get:JsonProperty("step_id") @param:JsonProperty("step_id")
        val stepId: Int,
        @field:JsonProperty("plan_sha256") @get:JsonProperty("plan_sha256") @param:JsonProperty("plan_sha256")
        val planSha256: String,
        @field:JsonProperty("payload_sha256") @get:JsonProperty("payload_sha256") @param:JsonProperty("payload_sha256")
        val payloadSha256: String,
        @field:JsonProperty("result") @get:JsonProperty("result") @param:JsonProperty("result")
        val result: String = RECONCILE_RESULT_STOPPED,
    )

    /** Durable immutable step receipt returned by `POST /api/v1/promotion/push` and replayed on exact retry. */
    data class StepReceipt(
        @field:JsonProperty("envelope_version") @get:JsonProperty("envelope_version") @param:JsonProperty("envelope_version")
        val envelopeVersion: Int = ENVELOPE_VERSION,
        @field:JsonProperty("operation_id") @get:JsonProperty("operation_id") @param:JsonProperty("operation_id")
        val operationId: String,
        @field:JsonProperty("step_id") @get:JsonProperty("step_id") @param:JsonProperty("step_id")
        val stepId: Int,
        @field:JsonProperty("plan_sha256") @get:JsonProperty("plan_sha256") @param:JsonProperty("plan_sha256")
        val planSha256: String,
        @field:JsonProperty("payload_sha256") @get:JsonProperty("payload_sha256") @param:JsonProperty("payload_sha256")
        val payloadSha256: String,
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        @field:JsonProperty("family") @get:JsonProperty("family") @param:JsonProperty("family")
        val family: String,
        @field:JsonProperty("format_version") @get:JsonProperty("format_version") @param:JsonProperty("format_version")
        val formatVersion: Int,
        @field:JsonProperty("objects") @get:JsonProperty("objects") @param:JsonProperty("objects")
        val objects: List<ReceiptObject>,
        @field:JsonProperty("counts") @get:JsonProperty("counts") @param:JsonProperty("counts")
        val counts: ReceiptCounts,
        @field:JsonProperty("lake_warnings") @get:JsonProperty("lake_warnings") @param:JsonProperty("lake_warnings")
        val lakeWarnings: LakeWarnings,
    )

    /** One distinct object row in [StepReceipt.objects], in first-appearance order. */
    data class ReceiptObject(
        @field:JsonProperty("identity") @get:JsonProperty("identity") @param:JsonProperty("identity")
        val identity: List<String>,
        @field:JsonProperty("object_created") @get:JsonProperty("object_created") @param:JsonProperty("object_created")
        val objectCreated: Boolean,
        @field:JsonProperty("outcomes") @get:JsonProperty("outcomes") @param:JsonProperty("outcomes")
        val outcomes: List<ReceiptOutcome>,
        @field:JsonProperty("metadata") @get:JsonProperty("metadata") @param:JsonProperty("metadata")
        val metadata: Map<String, Any?> = emptyMap(),
    )

    /** One release outcome inside [ReceiptObject.outcomes]. */
    data class ReceiptOutcome(
        @field:JsonProperty("version") @get:JsonProperty("version") @param:JsonProperty("version")
        val version: Int,
        @field:JsonProperty("body_hash") @get:JsonProperty("body_hash") @param:JsonProperty("body_hash")
        val bodyHash: String,
        @field:JsonProperty("result") @get:JsonProperty("result") @param:JsonProperty("result")
        val result: String,
        @field:JsonProperty("visibility") @get:JsonProperty("visibility") @param:JsonProperty("visibility")
        val visibility: String,
    )

    /** Nonnegative summary counts on [StepReceipt.counts]. */
    data class ReceiptCounts(
        @field:JsonProperty("objects") @get:JsonProperty("objects") @param:JsonProperty("objects")
        val objects: Int,
        @field:JsonProperty("added") @get:JsonProperty("added") @param:JsonProperty("added")
        val added: Int,
        @field:JsonProperty("unchanged") @get:JsonProperty("unchanged") @param:JsonProperty("unchanged")
        val unchanged: Int,
        @field:JsonProperty("staged") @get:JsonProperty("staged") @param:JsonProperty("staged")
        val staged: Int,
    )

    /** #791 — one resolved lake table position carried by a step's `lake_references`. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeReference(
        @field:JsonProperty("family") @get:JsonProperty("family") @param:JsonProperty("family")
        val family: String,
        @field:JsonProperty("name") @get:JsonProperty("name") @param:JsonProperty("name")
        val name: String,
        @field:JsonProperty("version")
        @get:JsonProperty("version")
        @param:JsonProperty("version", required = true)
        @field:JsonSetter(nulls = Nulls.FAIL)
        @param:JsonSetter(nulls = Nulls.FAIL)
        val version: Int,
        @field:JsonProperty("node_id") @get:JsonProperty("node_id") @param:JsonProperty("node_id")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val nodeId: String? = null,
        @field:JsonProperty("selector") @get:JsonProperty("selector") @param:JsonProperty("selector")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val selector: String? = null,
        @field:JsonProperty("datasource") @get:JsonProperty("datasource") @param:JsonProperty("datasource")
        val datasource: String,
        @field:JsonProperty("written") @get:JsonProperty("written") @param:JsonProperty("written")
        val written: LakeWrittenName,
        @field:JsonProperty("resolved") @get:JsonProperty("resolved") @param:JsonProperty("resolved")
        val resolved: LakeIdentity,
    )

    /** #791 — a lake table name as the SQL writes it. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeWrittenName(
        @field:JsonProperty("catalog") @get:JsonProperty("catalog") @param:JsonProperty("catalog")
        val catalog: String? = null,
        @field:JsonProperty("schema") @get:JsonProperty("schema") @param:JsonProperty("schema")
        val schema: String? = null,
        @field:JsonProperty("table") @get:JsonProperty("table") @param:JsonProperty("table")
        val table: String,
    )

    /** #791 — a lake table identity: namespace segments outermost first and table name. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeIdentity(
        @field:JsonProperty("namespace")
        @get:JsonProperty("namespace")
        @param:JsonProperty("namespace")
        @field:JsonSetter(contentNulls = Nulls.FAIL)
        @param:JsonSetter(contentNulls = Nulls.FAIL)
        val namespace: List<String>,
        @field:JsonProperty("table") @get:JsonProperty("table") @param:JsonProperty("table")
        val table: String,
    )

    /** #791 — receiver lake resolution comparison in [StepReceipt.lakeWarnings]. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeWarnings(
        @field:JsonProperty("compared") @get:JsonProperty("compared") @param:JsonProperty("compared")
        val compared: Boolean,
        @field:JsonProperty("total") @get:JsonProperty("total") @param:JsonProperty("total")
        val total: Int = 0,
        @field:JsonProperty("rows") @get:JsonProperty("rows") @param:JsonProperty("rows")
        @field:JsonSetter(contentNulls = Nulls.FAIL)
        @param:JsonSetter(contentNulls = Nulls.FAIL)
        val rows: List<LakeWarning> = emptyList(),
    ) {
        companion object {
            val NOT_COMPARED = LakeWarnings(compared = false, total = 0, rows = emptyList())
        }
    }

    /** #791 — one lake resolution difference row. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeWarning(
        @field:JsonProperty("family") @get:JsonProperty("family") @param:JsonProperty("family")
        val family: String,
        @field:JsonProperty("name") @get:JsonProperty("name") @param:JsonProperty("name")
        val name: String,
        @field:JsonProperty("version") @get:JsonProperty("version") @param:JsonProperty("version")
        val version: Int,
        @field:JsonProperty("node_id") @get:JsonProperty("node_id") @param:JsonProperty("node_id")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val nodeId: String? = null,
        @field:JsonProperty("selector") @get:JsonProperty("selector") @param:JsonProperty("selector")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val selector: String? = null,
        @field:JsonProperty("datasource") @get:JsonProperty("datasource") @param:JsonProperty("datasource")
        val datasource: String,
        @field:JsonProperty("written") @get:JsonProperty("written") @param:JsonProperty("written")
        val written: LakeWrittenName,
        @field:JsonProperty("sender") @get:JsonProperty("sender") @param:JsonProperty("sender")
        val sender: LakeIdentity,
        @field:JsonProperty("target") @get:JsonProperty("target") @param:JsonProperty("target")
        val target: LakeIdentity,
    )

    /** #792 (rest-api §18.3) — lake table states question request. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeTableStatesRequest(
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        @field:JsonProperty("rows") @get:JsonProperty("rows") @param:JsonProperty("rows")
        val rows: List<LakeTableStatesRow?>,
    ) {
        companion object {
            const val MAX_ROWS = 500
        }
    }

    /** #792 — one asked lake table position. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeTableStatesRow(
        @field:JsonProperty("datasource") @get:JsonProperty("datasource") @param:JsonProperty("datasource")
        val datasource: String,
        @field:JsonProperty("written") @get:JsonProperty("written") @param:JsonProperty("written")
        val written: LakeWrittenName,
    )

    /** #792 — lake table states answer. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeTableStatesAnswer(
        @field:JsonProperty("rows") @get:JsonProperty("rows") @param:JsonProperty("rows")
        val rows: List<LakeTableStatesAnswerRow>,
    )

    /** #792 — one answered lake table position. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LakeTableStatesAnswerRow(
        @field:JsonProperty("datasource") @get:JsonProperty("datasource") @param:JsonProperty("datasource")
        val datasource: String,
        @field:JsonProperty("written") @get:JsonProperty("written") @param:JsonProperty("written")
        val written: LakeWrittenName,
        @field:JsonProperty("state") @get:JsonProperty("state") @param:JsonProperty("state")
        val state: String,
        @field:JsonProperty("resolved") @get:JsonProperty("resolved") @param:JsonProperty("resolved")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val resolved: LakeIdentity? = null,
    )

    /** #792 — the four state words of an answer row. */
    object LakeTableStateWord {
        const val AVAILABLE = "available"
        const val ABSENT = "absent"
        const val UNRESOLVED = "unresolved"
        const val NOT_CHECKED = "not_checked"
    }
}
