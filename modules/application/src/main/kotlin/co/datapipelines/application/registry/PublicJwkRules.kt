package co.datapipelines.application.registry

import com.fasterxml.jackson.databind.JsonNode
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64

/**
 * What a pinned service key must be (#1293 round 5, R5-D6): a public verification key the JDK can build
 * (`java.security.KeyFactory`, no other library). `kty` `RSA` with `n` and `e` and a modulus of at least 2048 bits, or
 * `kty` `EC` on `P-256`, `P-384` or `P-521` with a point on that curve; no private member; `use` absent or `sig`;
 * `key_ops` absent or only `verify`; `alg`, when present, an `RS`, `PS` or `ES` algorithm; `kid`, when present, the pin's.
 */
internal object PublicJwkRules {
    const val PRIVATE_OR_SYMMETRIC = "private_or_symmetric_key_forbidden"
    const val INVALID_PUBLIC_KEY = "invalid_public_key"

    private val PRIVATE_MEMBERS = listOf("d", "p", "q", "dp", "dq", "qi", "oth", "k")
    private val SIGNING_ALGORITHMS = Regex("^(RS|PS|ES)(256|384|512)$")
    private val CURVES = mapOf("P-256" to "secp256r1", "P-384" to "secp384r1", "P-521" to "secp521r1")
    private const val MIN_RSA_BITS = 2048
    private const val CUBE = 3

    /** The refusal reason for [node] pinned under [kid], or null when it is an acceptable public verification key. */
    fun refusal(
        node: JsonNode?,
        kid: String,
    ): String? =
        when {
            node == null || !node.isObject -> INVALID_PUBLIC_KEY
            PRIVATE_MEMBERS.any(node::has) || node.path("kty").asText() == "oct" -> PRIVATE_OR_SYMMETRIC
            !usageAllowed(node, kid) || !buildsPublicKey(node) -> INVALID_PUBLIC_KEY
            else -> null
        }

    private fun usageAllowed(
        node: JsonNode,
        kid: String,
    ): Boolean {
        val use = node.get("use")
        val ops = node.get("key_ops")
        val alg = node.get("alg")
        val ownKid = node.get("kid")
        return (use == null || use.asText() == "sig") &&
            (ops == null || (ops.isArray && ops.all { it.isTextual && it.asText() == "verify" })) &&
            (alg == null || SIGNING_ALGORITHMS.matches(alg.asText())) &&
            (ownKid == null || ownKid.asText() == kid)
    }

    private fun buildsPublicKey(node: JsonNode): Boolean =
        runCatching {
            when (node.path("kty").asText()) {
                "RSA" -> isStrongRsa(node)
                "EC" -> isPointOnNamedCurve(node)
                else -> false
            }
        }.getOrDefault(false)

    private fun isStrongRsa(node: JsonNode): Boolean {
        val spec = RSAPublicKeySpec(unsigned(node, "n"), unsigned(node, "e"))
        val key = KeyFactory.getInstance("RSA").generatePublic(spec) as RSAPublicKey
        return key.modulus.bitLength() >= MIN_RSA_BITS
    }

    private fun isPointOnNamedCurve(node: JsonNode): Boolean {
        val curve = CURVES[node.path("crv").asText()] ?: return false
        val params = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec(curve)) }
        val spec = params.getParameterSpec(ECParameterSpec::class.java)
        val point = ECPoint(unsigned(node, "x"), unsigned(node, "y"))
        if (!onCurve(point, spec)) return false
        KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, spec))
        return true
    }

    /** `y² = x³ + ax + b (mod p)`, with both coordinates in the field: the JDK builds a key from an off-curve point. */
    private fun onCurve(
        point: ECPoint,
        spec: ECParameterSpec,
    ): Boolean {
        val prime = (spec.curve.field as ECFieldFp).p
        val x = point.affineX
        val y = point.affineY
        val inField = x.signum() >= 0 && x < prime && y.signum() >= 0 && y < prime
        val rhs =
            x
                .pow(CUBE)
                .add(spec.curve.a.multiply(x))
                .add(spec.curve.b)
                .mod(prime)
        return inField && y.multiply(y).mod(prime) == rhs
    }

    private fun unsigned(
        node: JsonNode,
        field: String,
    ): BigInteger {
        val text = node.get(field)?.takeIf { it.isTextual }?.asText()
        requireNotNull(text) { "JWK member '$field' is required" }
        return BigInteger(1, Base64.getUrlDecoder().decode(text))
    }
}
