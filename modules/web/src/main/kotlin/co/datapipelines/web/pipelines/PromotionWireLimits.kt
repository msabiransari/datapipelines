package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.CanonicalLimitException
import co.datapipelines.application.promotion.PromotionCanonicalJson
import co.datapipelines.dependencies.CodecLimits
import co.datapipelines.pipeline.RequestLimits

/**
 * The bounds of ONE promotion step on this deployment (#1291 R3-D4), the same on both peers: a step's serialized and
 * canonical bytes are at most the configured `datapipelines.web.max-request-bytes` ([maxRequestBytes]), so a body the HTTP
 * cap admits is never refused by a second, smaller constant, and a small body cannot expand without bound. A whole plan has
 * no byte bound of its own.
 */
class PromotionWireLimits(
    val maxRequestBytes: Long = RequestLimits.DEFAULT_MAX_REQUEST_BYTES,
) {
    /** The canonical encoder's limits for one step: the configured bytes; depth and digits stay the encoder's own. */
    val canonical: PromotionCanonicalJson.Limits = PromotionCanonicalJson.Limits(maxBytes = Math.toIntExact(maxRequestBytes))

    /** SENDER: [block]'s canonicalization, where passing a bound refuses the press before anything is written or sent. */
    fun <T> orRefusePress(block: () -> T): T =
        try {
            block()
        } catch (e: CanonicalLimitException) {
            throw PromotionRefusals.planLimitExceeded(e.bound.wire, e.maximum, e)
        }

    /** SENDER: one serialized step of [size] bytes; over the cap, the press is refused. */
    fun requireStepFits(size: Int) {
        if (size > maxRequestBytes) throw PromotionRefusals.planLimitExceeded(PromotionRefusals.LIMIT_BYTES, canonical.maxBytes)
    }

    /** RECEIVER: `payload_sha256` of [push], where passing a bound is a malformed step, before any read or write. */
    fun payloadSha256OrMalformed(push: PromotionWire.PushStep): String =
        try {
            PromotionWireParser.payloadSha256(push, canonical)
        } catch (e: CanonicalLimitException) {
            throw PromotionStepShape.malformed(PromotionStepShape.REASON_ENTRY_INVALID, "limit" to e.bound.wire, cause = e)
        }

    companion object {
        /**
         * The codec bound for a body that already passed the step bound above, or that this server stores: the highest value
         * the configured cap may take, so a deployment whose cap was raised reads back what it accepted.
         */
        val CODEC: CodecLimits = CodecLimits(maxBytes = Math.toIntExact(RequestLimits.MAX_REQUEST_BYTES))

        /** The bound for JSON this server derives itself (a receipt, a requirement list): the same ceiling. */
        val DERIVED: PromotionCanonicalJson.Limits = PromotionCanonicalJson.Limits(maxBytes = CODEC.maxBytes)
    }
}
