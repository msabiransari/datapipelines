package co.datapipelines.application.oauth

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.time.Instant
import java.util.Date
import java.util.UUID

/** Client assertions as a confidential client would sign them; every part can be made wrong. */
internal object ClientAssertionFixture {
    @Suppress("LongParameterList") // one parameter per part a test makes wrong
    fun signed(
        clientId: UUID,
        audience: String,
        key: RSAKey,
        kid: String = key.keyID,
        jti: String = UUID.randomUUID().toString(),
        seconds: Long = 120,
        header: (JWSHeader.Builder) -> JWSHeader.Builder = { it },
    ): String {
        val now = Instant.now()
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(clientId.toString())
                .subject(clientId.toString())
                .audience(audience)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(seconds)))
                .jwtID(jti)
                .build()
        val jwsHeader = header(JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType.JWT).keyID(kid)).build()
        return SignedJWT(jwsHeader, claims).apply { sign(RSASSASigner(key)) }.serialize()
    }
}
