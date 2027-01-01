package co.datapipelines.application.pages

import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.RecordService
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.typesystem.DatapipelinesException

/**
 * Advances the peer content-store marker after a metadata-owned operation commits or cancels on metadata
 * (P5 P-10b: editor-shape mappings, SelectionService shape discard/purge, site settings, design writes).
 */
fun interface BoundPeerSettlement {
    fun settlePeer(
        reservation: WorkspaceReservation,
        outcome: OperationOutcome,
        deadlineNanos: Long,
    )

    fun settlePeer(
        reservation: WorkspaceReservation,
        outcome: OperationOutcome,
    ) = settlePeer(reservation, outcome, Long.MAX_VALUE)
}

/**
 * Live mutation-adapter contract reported by every installed Pages mutation adapter bean (I:257, 1349-r5 R4-4(d)).
 */
interface PagesWriterAdapter {
    val adapterId: String
    val protocolVersion: Int
}

/** One live writer adapter bound on this serving replica (I:257, 1349-r5 R4-4(d)). */
data class BoundWriterAdapter(
    val id: String,
    val protocolVersion: Int,
) {
    init {
        require(id.isNotBlank() && protocolVersion > 0)
    }
}

/**
 * Runtime writer-adapter inventory verified at enrolled startup and in Application's site-enablement precheck
 * before any `sites.enabled` write (I:257, P5 P-8).
 */
class PagesWriterInventory(
    val adapters: Map<String, BoundWriterAdapter>,
    private val capabilities: PagesCapabilities? = null,
) {
    /** Verifies every required mutation path has a live adapter bound at a supported protocol level. */
    fun verifyAllRequired(fleet: PagesCapabilities? = capabilities) {
        val missing =
            REQUIRED.entries.mapNotNull { (id, spec) ->
                val bound = adapters[id]
                val supportedByFleet =
                    fleet == null ||
                        fleet.writers[spec.capabilityKey]?.contains(bound?.protocolVersion ?: -1) == true
                if (bound == null || bound.protocolVersion != spec.protocolVersion || !supportedByFleet) {
                    "$id@${spec.protocolVersion}"
                } else {
                    null
                }
            }
        if (missing.isNotEmpty()) {
            throw DatapipelinesException(
                PagesErrorCodes.PAGE_REQUIREMENT_MISSING,
                "Missing or unsupported required Pages writer adapter(s): ${missing.joinToString(", ")}",
                mapOf("missing_adapters" to missing),
            )
        }
    }

    data class RequiredAdapterSpec(
        val protocolVersion: Int,
        val capabilityKey: String,
    )

    companion object {
        const val WORKSPACE_LIFECYCLE = "pages.workspace-lifecycle"
        const val DATASOURCE_GRANTS = "pages.datasource-grants"
        const val PIPELINE_LIFECYCLE = "pages.pipeline-lifecycle"
        const val DESIGN_SELECTION = "pages.design-selection"
        const val SITE_CONTENT_STORE = "pages.site-content-store"
        const val EDITOR_SHAPE_MAPPING = "pages.editor-shape-mapping"
        const val EDITORIAL_RECORD_WRITER = RecordService.WRITER_ADAPTER_ID

        val REQUIRED: Map<String, RequiredAdapterSpec> =
            linkedMapOf(
                WORKSPACE_LIFECYCLE to RequiredAdapterSpec(1, "workspace-continuity"),
                DATASOURCE_GRANTS to RequiredAdapterSpec(1, "workspace-continuity"),
                PIPELINE_LIFECYCLE to RequiredAdapterSpec(1, "workspace-continuity"),
                DESIGN_SELECTION to RequiredAdapterSpec(1, "workspace-continuity"),
                SITE_CONTENT_STORE to RequiredAdapterSpec(1, "workspace-continuity"),
                EDITOR_SHAPE_MAPPING to RequiredAdapterSpec(1, "workspace-continuity"),
                EDITORIAL_RECORD_WRITER to RequiredAdapterSpec(RecordService.WRITER_PROTOCOL_VERSION, "content-session"),
            )

        /** Builds an inventory strictly from actual installed [PagesWriterAdapter] instances. */
        fun fromAdapters(
            installed: Collection<PagesWriterAdapter>,
            capabilities: PagesCapabilities? = null,
        ): PagesWriterInventory {
            val map = linkedMapOf<String, BoundWriterAdapter>()
            installed.forEach { adapter ->
                map[adapter.adapterId] = BoundWriterAdapter(adapter.adapterId, adapter.protocolVersion)
            }
            return PagesWriterInventory(map, capabilities)
        }

        /** Empty inventory for stock or disabled-site-only fixtures that never enable sites. */
        fun empty(): PagesWriterInventory = PagesWriterInventory(emptyMap())

        /** Returns the real [PagesDatasourceGrantFence] exposed purely as a [PagesWriterAdapter] for multi-module callers. */
        fun datasourceGrantAdapter(writer: DesignWriter): PagesWriterAdapter = PagesDatasourceGrantFence(writer)
    }
}
