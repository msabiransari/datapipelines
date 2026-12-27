package co.datapipelines.integration

import com.fasterxml.jackson.databind.ObjectMapper
import io.restassured.http.ContentType
import io.restassured.response.Response
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** One registered service of a running application (#1239): it proves itself with its own key and holds no secret of ours. */
internal class OauthLiveService(
    val id: UUID = UUID.randomUUID(),
    /** What it asks tokens for. */
    private val resource: String = OauthLiveClient.RESOURCE,
) {
    val account: UUID = UUID.randomUUID()
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(KEY_BITS) }.generateKeyPair()

    fun publicJwk(): String {
        val key = keys.public as RSAPublicKey
        val fields = mapOf("kty" to "RSA", "kid" to KID, "use" to "sig", "alg" to "RS256", "n" to number(key.modulus))
        return JSON.writeValueAsString(fields + ("e" to number(key.publicExponent)))
    }

    /** A fresh client assertion for one of the issuer's endpoints. */
    fun assertion(endpoint: String = OauthLiveClient.TOKEN): String {
        val now = Instant.now().epochSecond
        val claims =
            mapOf(
                "iss" to id.toString(),
                "sub" to id.toString(),
                "aud" to OauthLiveApp.BASE_URL + endpoint,
                "iat" to now,
                "exp" to now + LIFETIME_SECONDS,
                "jti" to UUID.randomUUID().toString(),
            )
        val signed = encoded(mapOf("alg" to "RS256", "typ" to "JWT", "kid" to KID)) + "." + encoded(claims)
        val signature = Signature.getInstance("SHA256withRSA")
        signature.initSign(keys.private)
        signature.update(signed.toByteArray(Charsets.US_ASCII))
        return signed + "." + URL.encodeToString(signature.sign())
    }

    fun token(
        port: Int,
        address: String?,
        assertion: String = assertion(),
    ): Response =
        post(
            port,
            address,
            OauthLiveClient.TOKEN,
            mapOf("grant_type" to "client_credentials", "resource" to resource),
            assertion,
        )

    fun revoke(
        port: Int,
        address: String?,
        token: String,
        assertion: String = assertion(OauthLiveClient.REVOKE),
    ): Response = post(port, address, OauthLiveClient.REVOKE, mapOf("token" to token), assertion)

    /** The delegated exchange of a subject token somebody picked up for this backend. */
    fun exchange(
        port: Int,
        address: String?,
        subjectToken: String,
        assertion: String = assertion(),
    ): Response =
        post(
            port,
            address,
            OauthLiveClient.TOKEN,
            mapOf(
                "grant_type" to "urn:ietf:params:oauth:grant-type:token-exchange",
                "subject_token" to subjectToken,
                "subject_token_type" to "urn:ietf:params:oauth:token-type:access_token",
                "resource" to resource,
            ),
            assertion,
        )

    private fun post(
        port: Int,
        address: String?,
        path: String,
        form: Map<String, String>,
        assertion: String,
    ): Response =
        OauthLiveClient
            .from(port, address)
            .contentType(ContentType.URLENC)
            .formParams(form + mapOf("client_assertion_type" to ASSERTION_TYPE, "client_assertion" to assertion))
            .post(path)

    private fun encoded(value: Map<String, Any>): String = URL.encodeToString(JSON.writeValueAsBytes(value))

    private fun number(value: BigInteger): String = URL.encodeToString(value.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())

    companion object {
        const val KID = "live-service-key"
        private const val KEY_BITS = 2048
        private const val LIFETIME_SECONDS = 120
        private const val ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
        private val URL = Base64.getUrlEncoder().withoutPadding()
        private val JSON = ObjectMapper()
    }
}
