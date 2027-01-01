package co.datapipelines.auth.oauth

import co.datapipelines.auth.SecretSealer
import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.util.UUID

/** A signed resource token and the key that signed it. [toString] never prints the token. */
class IssuedToken(
    val value: String,
    val signingKeyId: UUID,
    val kid: String,
) {
    override fun toString(): String = "IssuedToken(kid=$kid)"
}

/** Generates and seals issuer keys. Key generation is slow, so callers do it before they take a lock. */
class IssuerKeyFactory(
    private val sealer: SecretSealer,
    private val side: OauthSide,
) {
    fun prepare(): PreparedIssuerKey {
        val id = UUID.randomUUID()
        val kid = side.kidPrefix + id
        val key = generate(kid)
        return PreparedIssuerKey(
            id = id,
            kid = kid,
            publicJwkJson = key.toPublicJWK().toJSONString(),
            sealed = sealer.seal(key.toJSONString(), sealContext(kid)),
            encryptionKeyVersion = sealer.currentKeyVersion(),
        )
    }

    private fun generate(kid: String): RSAKey =
        try {
            RSAKeyGenerator(RSA_BITS)
                .keyID(kid)
                .algorithm(JWSAlgorithm.RS256)
                .keyUse(KeyUse.SIGNATURE)
                .generate()
        } catch (e: JOSEException) {
            throw IllegalStateException("an issuer key could not be generated", e)
        }

    internal fun open(signer: IssuerSignerRow): RSAKey = RSAKey.parse(sealer.open(signer.sealed, sealContext(signer.key.kid)))

    /** Binds the ciphertext to its side and key, so a value moved to another row or side does not open. */
    private fun sealContext(kid: String): String = "oauth-issuer-key:${side.name.lowercase()}:$kid"

    private companion object {
        const val RSA_BITS = 2048
    }
}

/**
 * Signs and verifies the resource tokens of one side (#1239 §A.4). Everything is read from the primary on every call: a key
 * revoked on one replica is refused on the other from the same commit, and no copy of private material outlives one signature.
 */
class IssuerSigningKeys(
    private val repository: IssuerSigningKeyRepository,
    private val factory: IssuerKeyFactory,
) {
    val side: OauthSide get() = repository.side

    /** Called before a mint's transaction: a key to use if this turns out to be the side's first mint, otherwise null. */
    fun prepareFirst(): PreparedIssuerKey? = if (repository.hasHistory()) null else factory.prepare()

    /**
     * Takes the issuer lock of an authorized mint and answers whether it can be signed. The side's very first mint stores
     * [first] here, in its own transaction, so a refused mint leaves no key and the other replica finds the winner's. A side
     * that lost its signer another way waits for the lifecycle; it never starts again by itself.
     */
    fun openForMint(first: PreparedIssuerKey?): Boolean {
        repository.lockIssuer(exclusive = first != null)
        if (first != null && !repository.hasHistory()) repository.insertSigner(first)
        return repository.currentSigner()?.key?.currentRestore == true
    }

    /** Signs [claims] after [openForMint] in the same transaction; null when the signer is gone. */
    fun sign(claims: JWTClaimsSet): IssuedToken? {
        val expiresAt = requireNotNull(claims.expirationTime) { "a resource token expires" }.toInstant()
        val signer = repository.currentSigner(forUpdate = true)?.takeIf { it.key.currentRestore } ?: return null
        check(repository.noteIssued(signer.key.kid, expiresAt) == 1) { "the locked signer records its last token" }
        val header =
            JWSHeader
                .Builder(JWSAlgorithm.RS256)
                .type(JOSEObjectType(side.jwtType))
                .keyID(signer.key.kid)
                .build()
        val token = SignedJWT(header, claims).apply { sign(RSASSASigner(factory.open(signer))) }.serialize()
        return IssuedToken(token, signer.key.id, signer.key.kid)
    }

    /** The key [signingKeyId] of a stored grant, for its fence and for the question whether it was withdrawn. */
    fun pinOf(signingKeyId: UUID): IssuerKeyPin? = repository.pinOf(signingKeyId)

    /** The key that may still prove a token naming [kid], or null once it is retired, spent, quarantined or unknown. */
    fun verificationKey(kid: String): IssuerVerificationKey? {
        val row = repository.find(kid)?.takeIf { it.provesTokens } ?: return null
        return IssuerVerificationKey(row.id, row.revision, RSAKey.parse(row.publicJwkJson))
    }

    /** The public key set. Reading it never creates a key: a side that issued nothing publishes an empty set. */
    fun publicKeys(): JWKSet = JWKSet(repository.published().map { RSAKey.parse(it.publicJwkJson).toPublicJWK() })
}

/** A live verification key at the revision it was read. */
class IssuerVerificationKey(
    val id: UUID,
    val revision: Long,
    val key: RSAKey,
)
