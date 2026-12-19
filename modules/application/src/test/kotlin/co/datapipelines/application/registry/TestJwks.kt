package co.datapipelines.application.registry

import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** Real public verification keys as JWK JSON, generated with the JDK, for service-key pins (#1293 r5 K1). */
internal object TestJwks {
    private val b64 = Base64.getUrlEncoder().withoutPadding()

    fun rsa(
        kid: String,
        bits: Int = 2048,
    ): String {
        val key =
            KeyPairGenerator
                .getInstance("RSA")
                .apply { initialize(bits) }
                .generateKeyPair()
                .public as RSAPublicKey
        return """{"kty":"RSA","kid":"$kid","n":"${enc(key.modulus)}","e":"${enc(key.publicExponent)}"}"""
    }

    fun ec(
        kid: String,
        crv: String = "P-256",
    ): String {
        val jdkName = mapOf("P-256" to "secp256r1", "P-384" to "secp384r1", "P-521" to "secp521r1").getValue(crv)
        val gen = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(jdkName)) }
        val key = gen.generateKeyPair().public as ECPublicKey
        val size = (key.params.curve.field.fieldSize + 7) / 8
        return """{"kty":"EC","kid":"$kid","crv":"$crv","x":"${fixed(key.w.affineX, size)}","y":"${fixed(key.w.affineY, size)}"}"""
    }

    private fun enc(value: BigInteger): String = b64.encodeToString(unsigned(value))

    private fun fixed(
        value: BigInteger,
        size: Int,
    ): String {
        val raw = unsigned(value)
        return b64.encodeToString(ByteArray(size - raw.size) + raw)
    }

    private fun unsigned(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
    }
}
