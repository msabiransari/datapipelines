package co.datapipelines.web.pipelines

import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.api.ApiResponse
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.requestlimits.StrictRequestBodies
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The RECEIVER half of promotion (rest-api.md §18, versioning §10, #1291 A1–A3).
 *
 * Three endpoints, and they are the ONLY routes under `/api/v1/promotion/`:
 * `PromotionServerKeyFilter` refuses every request on that prefix without a valid pre-shared
 * server key, and reads the key on no other prefix. `@RequiredScope` annotations declare the
 * §7.6 permission floor (`PROMOTION_INVENTORY_READ` and `PROMOTION_PUSH`).
 */
@RestController
@RequestMapping("/api/v1/promotion")
class PromotionController(
    private val inventoryService: PromotionInventoryService,
    private val receiveService: PromotionReceiveService,
    private val lakeTableStatesService: PromotionLakeTableStatesService,
) {
    /**
     * §18.1 — envelope v1 scoped inventory of [workspace].
     *
     * When BOTH [operationId] and [stepId] are supplied, performs an uncached peer-bound receipt lookup
     * returning `receipt` (exact committed step receipt JSON or `null`). Unpaired parameters are refused
     * with `400 pipeline.execution.invalid_parameter_type`. Normal inventory omits `receipt`.
     */
    @GetMapping("/inventory")
    @RequiredScope(Permission.PROMOTION_INVENTORY_READ)
    fun inventory(
        @RequestParam workspace: String,
        @RequestParam(name = "operation_id", required = false) operationId: String? = null,
        @RequestParam(name = "step_id", required = false) stepId: Int? = null,
    ): ApiResponse<Any> {
        val trimmedWorkspace = workspace.trim()
        if (operationId == null && stepId == null) {
            return ApiResponse.of(inventoryService.inventoryOf(trimmedWorkspace))
        }
        val failure =
            when {
                operationId == null -> shapeRefusal("operation_id", "a canonical UUID paired with step_id")
                stepId == null -> shapeRefusal("step_id", "a positive integer paired with operation_id")
                !PromotionStepShape.canonicalUuid(operationId) -> shapeRefusal("operation_id", "a canonical UUID")
                stepId < 1 -> shapeRefusal("step_id", "a positive integer")
                else -> null
            }
        if (failure != null) throw failure
        return ApiResponse.of(
            inventoryService.inventoryWithReceipt(
                workspaceName = trimmedWorkspace,
                operationId = UUID.fromString(operationId!!),
                stepId = stepId!!,
                peer = currentPrincipal(),
            ),
        )
    }

    /**
     * §18.2 — envelope v1 atomic step save OR A3 `reconcile_only` settlement.
     *
     * Accepts raw UTF-8 JSON bytes for strict streaming UTF-8 validation, duplicate-key rejection,
     * exact decimal preservation (`3.10`), and closed-field envelope v1 parsing.
     */
    @PostMapping("/push", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @RequiredScope(Permission.PROMOTION_PUSH)
    fun push(
        @RequestBody(required = false) rawBody: ByteArray?,
    ): ApiResponse<JsonNode> {
        val parsed = PromotionWireParser.parsePushBody(rawBody ?: ByteArray(0))
        val peer = currentPrincipal()
        val result =
            when (parsed) {
                is ParsedPushBody.DataStep -> receiveService.applyPush(parsed.step, peer)
                is ParsedPushBody.Reconcile -> receiveService.reconcileOnly(parsed.request, peer)
            }
        return ApiResponse.of(result)
    }

    /**
     * §18.3 (#792) — the lake question: for the workspace named in the body, the state of each
     * asked lake table name on THIS deployment (`available`, `absent`, `unresolved`, `not_checked`).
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

    private fun shapeRefusal(
        path: String,
        expected: String,
    ) = ApiException(
        PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
        "'$path' must be $expected.",
        mapOf("reason" to StrictRequestBodies.REASON_WRONG_TYPE, "path" to path, "expected" to expected),
    )
}
