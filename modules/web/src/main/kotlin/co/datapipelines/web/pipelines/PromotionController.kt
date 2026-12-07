package co.datapipelines.web.pipelines

import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.api.ApiResponse
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.requestlimits.StrictRequestBodies
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * The RECEIVER half of promotion (rest-api.md §18, versioning §10).
 *
 * Three endpoints, and they are the ONLY routes under `/api/v1/promotion/`:
 * `PromotionServerKeyFilter` refuses every request on that prefix without a valid pre-shared
 * server key, and reads the key on no other prefix. So the credential's scope (§10.6: "the
 * promotion/import endpoint ONLY … it grants no read access") is a property of the URL space
 * rather than of a per-handler check somebody could forget.
 *
 * The `@RequiredScope` annotations are the second gate, not the first. The peer authenticates
 * as R7's system service account with `author`, which satisfies both — they are here because
 * `ScopeInterceptor` default-denies unannotated handlers under `/api/`, and a route that
 * declares the §7.6 operation it implements is the house rule for every REST surface. A future
 * refactor that let another credential reach these handlers would still meet a declared floor.
 *
 * **No MCP tool and no schedule**: §10.1 D8 makes promotion a human action, and this round's
 * fence excludes `modules/mcp-server` to make that mechanical rather than remembered.
 */
@RestController
@RequestMapping("/api/v1/promotion")
class PromotionController(
    private val inventoryService: PromotionInventoryService,
    private val receiveService: PromotionReceiveService,
    /** #792 — the lake question's service (§18.3). */
    private val lakeTableStatesService: PromotionLakeTableStatesService,
) {
    /**
     * §18.1 — what this deployment already holds in [workspace], plus its datasource names and
     * its posture. The sender's whole delta input (§10.2) and §10.5's pre-validation set, in
     * one round trip. Since #523 it also says the promotion level it takes (`promotion_steps`) and,
     * per family, what it stores (`stored_releases`: T, its hash and the pointer word, never a draft's
     * number, hash or name).
     *
     * An unknown workspace is `workspace.not_found` (404), not the no-oracle 403 an ordinary
     * caller gets: the peer is a trusted deployment, and "you do not have that workspace" is
     * the answer its operator needs.
     */
    @GetMapping("/inventory")
    @RequiredScope(Permission.PROMOTION_INVENTORY_READ)
    fun inventory(
        @RequestParam workspace: String,
    ): ApiResponse<PromotionWire.Inventory> = ApiResponse.of(inventoryService.inventoryOf(workspace.trim()))

    /**
     * §18.2 — apply ONE STEP (#523, promotion-tree-walk R7): one object's releases, or the releases of the objects that
     * need each other, in ascending order, saved whole or not at all in one transaction with its accepted audit row
     * (§10.4). The answer is the step's report: the six counts and one `objects` row per object, each release `added` or
     * `unchanged`. A body without `run_id` (an older sender's batch) is refused whole, before any import
     * (`pipeline.promotion.sender_outdated`); the shape rules and their order are the receive service's.
     */
    @PostMapping("/push")
    @RequiredScope(Permission.PROMOTION_PUSH)
    fun push(
        @RequestBody tree: JsonNode,
    ): ApiResponse<PromotionWire.Applied> =
        // #333: the strict read. The batch keeps `ignoreUnknown` (a cross-version wire), so only the
        // coercion half applies to it - a number where a string is declared is refused.
        ApiResponse.of(receiveService.apply(StrictRequestBodies.bind<PromotionWire.Batch>(tree), currentPrincipal()))

    /**
     * §18.3 (#792, promotion-tree-walk R4.5) — the lake question: for the workspace named in the body, the state of each
     * asked lake table name on THIS deployment (`available`, `absent`, `unresolved`, `not_checked`), in the order asked.
     * Read-only: a POST because it carries a body. It declares the inventory's permission — the receiver's role holds it
     * and no other role does — and answers nothing the inventory's key could not learn from a push's 409.
     *
     * In this order, before any read: the strict bind (a cross-version wire, `ignoreUnknown`); more than
     * [PromotionWire.LakeTableStatesRequest.MAX_ROWS] rows; a `null` row (by its index, never its value). Then the
     * service, with the workspace name TRIMMED here as the inventory route trims its parameter.
     */
    @PostMapping("/lake-table-states")
    @RequiredScope(Permission.PROMOTION_INVENTORY_READ)
    fun lakeTableStates(
        @RequestBody tree: JsonNode,
    ): ApiResponse<PromotionWire.LakeTableStatesAnswer> {
        val request = StrictRequestBodies.bind<PromotionWire.LakeTableStatesRequest>(tree)
        if (request.rows.size > PromotionWire.LakeTableStatesRequest.MAX_ROWS) {
            throw shapeRefusal("rows", "an array of at most ${PromotionWire.LakeTableStatesRequest.MAX_ROWS} rows")
        }
        val rows =
            request.rows.mapIndexed { index, row -> row ?: throw shapeRefusal("rows[$index]", "an object") }
        return ApiResponse.of(lakeTableStatesService.answer(request.workspace.trim(), rows))
    }

    /** The strict bind's shape (`wrong_type`, the path, what was expected) for a refusal the binder cannot make. */
    private fun shapeRefusal(
        path: String,
        expected: String,
    ) = ApiException(
        PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
        "'$path' must be $expected.",
        mapOf("reason" to StrictRequestBodies.REASON_WRONG_TYPE, "path" to path, "expected" to expected),
    )
}
