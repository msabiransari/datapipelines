package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.web.api.ApiException

/** What a target must declare before an API endpoint step is sent to it — at planning and again before a resend (#1291). */
internal object PromotionEndpointCapabilities {
    private const val METHOD_COMPONENT = 1

    /** Why [target] cannot take the routes of [identities] (`path`, `method`), or null when it declares all they need. */
    fun refusal(
        target: TargetInventoryProjection,
        identities: List<List<String>>,
    ): ApiException? {
        val caps = target.familyInfo(FamilyKey.API_ENDPOINT)?.capabilities.orEmpty()
        if (caps["exact_pin"] != true || strings(caps["request_body_modes"]).isEmpty()) {
            return PromotionRefusals.familyUnsupported(
                FamilyKey.API_ENDPOINT.wire,
                "The promotion target does not declare required API endpoint exact_pin and request_body_modes capabilities.",
            )
        }
        val methods = strings(caps["methods"])
        val missing = identities.mapNotNull { it.getOrNull(METHOD_COMPONENT) }.firstOrNull { it !in methods } ?: return null
        return PromotionRefusals.familyUnsupported(
            FamilyKey.API_ENDPOINT.wire,
            "The promotion target does not support API endpoint method '$missing'.",
        )
    }

    private fun strings(value: Any?): Set<String> = (value as? List<*>).orEmpty().mapNotNull { it as? String }.toSet()
}
