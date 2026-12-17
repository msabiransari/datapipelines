package co.datapipelines.application.business

import co.datapipelines.application.promotion.CanonicalLimitException
import co.datapipelines.application.promotion.PromotionCanonicalJson
import co.datapipelines.auth.business.BusinessDigestSupport
import co.datapipelines.authorization.BusinessError
import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.json.JsonMapper

/**
 * The content digest of a Business definition or custom role version: SHA-256 of the canonical JSON form, the one
 * promotion uses, so spacing and key order never change it.
 */
object BusinessContentDigest {
    private val mapper: JsonMapper =
        JsonMapper
            .builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build()

    /** The digest of [contentJson]; null when it is not one JSON object the canonical form can take. */
    fun of(contentJson: String): String? =
        try {
            mapper.readTree(contentJson)?.takeIf { it.isObject }?.let { PromotionCanonicalJson.sha256Hex(it) }
        } catch (_: JacksonException) {
            null
        } catch (_: CanonicalLimitException) {
            null
        }

    internal fun refusal(
        contentJson: String,
        claimedDigest: String,
    ): OpResult.Fail? {
        val actual = of(contentJson)
        val reason =
            when {
                actual == null -> "content_json_invalid"
                !BusinessDigestSupport.constantTimeEquals(actual, claimedDigest) -> "content_digest_mismatch"
                else -> null
            }
        return reason?.let { OpResult.Fail(BusinessError.INVALID_INPUT, it) }
    }
}
