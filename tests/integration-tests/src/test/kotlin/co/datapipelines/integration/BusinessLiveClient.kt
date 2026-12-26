package co.datapipelines.integration

import co.datapipelines.auth.oauth.OauthPaths
import co.datapipelines.auth.oauth.OpaqueSecrets
import io.restassured.http.ContentType
import io.restassured.response.Response
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/** One Business browser application (#1239 §A.2) and the single authorization request it makes. */
internal class BusinessLiveClient(
    val id: UUID,
    val origin: String,
    private val redirect: String,
) {
    private val verifier = OpaqueSecrets.generate()
    private val challenge =
        Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
        )

    fun providers(port: Int): Response =
        OauthLiveClient
            .from(port, null)
            .header("Origin", origin)
            .queryParams(mapOf("client_id" to id.toString(), "resource" to RESOURCE))
            .get(OauthPaths.BUSINESS_PROVIDERS)

    fun authorize(port: Int): Response =
        OauthLiveClient
            .from(port, null)
            .redirects()
            .follow(false)
            .queryParams(
                mapOf(
                    "response_type" to "code",
                    "client_id" to id.toString(),
                    "redirect_uri" to redirect,
                    "state" to STATE,
                    "code_challenge" to challenge,
                    "code_challenge_method" to "S256",
                    "resource" to RESOURCE,
                ),
            ).get(OauthLiveClient.AUTHORIZE)

    fun redeem(
        port: Int,
        code: String,
    ): Response =
        OauthLiveClient
            .from(port, null)
            .header("Origin", origin)
            .contentType(ContentType.URLENC)
            .formParams(
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "client_id" to id.toString(),
                    "redirect_uri" to redirect,
                    "resource" to RESOURCE,
                    "code_verifier" to verifier,
                ),
            ).post(OauthLiveClient.TOKEN)

    fun open(
        port: Int,
        opening: String,
        cookies: Map<String, String> = emptyMap(),
        from: String = origin,
    ): Response =
        OauthLiveClient
            .from(port, null)
            .header("Origin", from)
            .header("Authorization", "Bearer $opening")
            .cookies(cookies)
            .contentType(ContentType.JSON)
            .body("{}")
            .post(OauthPaths.BUSINESS_OPEN)

    /** The parameters this application was sent back with; any other place is a failure. */
    fun returned(answer: Response): Map<String, String> {
        val location = requireNotNull(answer.header("Location")) { "no redirect: ${answer.statusCode}" }
        check(location.startsWith("$redirect?")) { "not the registered return: ${location.substringBefore('?')}" }
        return query(location)
    }

    companion object {
        const val STATE = "business-state"
        const val RESOURCE = "https://api.example.test/live"

        fun query(location: String): Map<String, String> =
            URI(location).rawQuery.split("&").associate {
                it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
            }
    }
}
