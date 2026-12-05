package co.datapipelines.web.pipelines

import co.datapipelines.application.lake.LakeNameStates
import java.util.UUID

/**
 * #792 §B (rest-api §18.3) — the RECEIVER's lake question: for the workspace named, which of these written lake table
 * names this deployment can serve, row by row, in the order asked.
 *
 * The workspace is resolved by the inventory's own lookup ([PromotionInventoryService.workspaceIdOf]) BEFORE anything
 * else is read, so an unknown name is the inventory's own `workspace.not_found` (404) whatever the rows. The name is
 * used as given: the route trimmed it. [LakeNameStates] is called exactly once, an empty list included (it reads
 * nothing then); its identity, when there is one, becomes `resolved` as `namespace` and `table`, and is omitted
 * otherwise. Read-only: nothing is written and nothing is kept between calls.
 */
class PromotionLakeTableStatesService(
    /** The inventory's workspace lookup by NAME; throws `workspace.not_found` for a name this deployment does not have. */
    private val workspaceIdOf: (String) -> UUID,
    private val states: LakeNameStates,
) {
    /** The production wiring: the inventory service's lookup. */
    constructor(inventory: PromotionInventoryService, states: LakeNameStates) : this(inventory::workspaceIdOf, states)

    /** The answer to [rows] for [workspace], one row per asked row, in the order asked. */
    fun answer(
        workspace: String,
        rows: List<PromotionWire.LakeTableStatesRow>,
    ): PromotionWire.LakeTableStatesAnswer {
        val workspaceId = workspaceIdOf(workspace)
        val asked = rows.map { LakeNameStates.Asked(it.datasource, it.written.catalog, it.written.schema, it.written.table) }
        return PromotionWire.LakeTableStatesAnswer(
            states.states(workspaceId, asked).map { answered ->
                PromotionWire.LakeTableStatesAnswerRow(
                    datasource = answered.asked.datasource,
                    written = PromotionWire.LakeWrittenName(answered.asked.catalog, answered.asked.schema, answered.asked.table),
                    state = answered.state,
                    resolved = answered.identity?.let { PromotionWire.LakeIdentity(it.namespace, it.table) },
                )
            },
        )
    }
}
