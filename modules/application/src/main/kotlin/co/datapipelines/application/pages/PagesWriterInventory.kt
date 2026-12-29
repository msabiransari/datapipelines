package co.datapipelines.application.pages

import co.datapipelines.pages.OperationOutcome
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
    )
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
) {
    /** Verifies every required mutation path has a live adapter bound at its expected protocol level. */
    fun verifyAllRequired() {
        val missing =
            REQUIRED.entries.mapNotNull { (id, requiredVersion) ->
                val bound = adapters[id]
                if (bound == null || bound.protocolVersion != requiredVersion) {
                    "$id@$requiredVersion"
                } else {
                    null
                }
            }
        if (missing.isNotEmpty()) {
            throw DatapipelinesException(
                PagesErrorCodes.PAGE_REQUIREMENT_MISSING,
                "Missing required Pages writer adapter(s): ${missing.joinToString(", ")}",
                mapOf("missing_adapters" to missing),
            )
        }
    }

    fun without(adapterId: String): PagesWriterInventory = PagesWriterInventory(adapters - adapterId)

    companion object {
        const val WORKSPACE_LIFECYCLE = "workspace.lifecycle"
        const val DATASOURCE_GRANTS = "datasource.grants"
        const val PIPELINE_LIFECYCLE = "pipeline.lifecycle"
        const val DESIGN_WRITER = "pages.design.writer"
        const val EDITORIAL_RECORD_WRITER = RecordService.WRITER_ADAPTER_ID

        val REQUIRED: Map<String, Int> =
            linkedMapOf(
                WORKSPACE_LIFECYCLE to 1,
                DATASOURCE_GRANTS to 1,
                PIPELINE_LIFECYCLE to 1,
                DESIGN_WRITER to 1,
                EDITORIAL_RECORD_WRITER to RecordService.WRITER_PROTOCOL_VERSION,
            )

        fun complete(): PagesWriterInventory = PagesWriterInventory(REQUIRED.mapValues { (id, ver) -> BoundWriterAdapter(id, ver) })
    }
}
