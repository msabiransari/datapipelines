package co.datapipelines.application.oauth

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.transition.IssuerKeyLifecycleSpec
import co.datapipelines.application.transition.WriteRecoveryAssembly
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.oauth.IssuerKeyAction
import co.datapipelines.auth.oauth.IssuerKeyCommandRepository
import co.datapipelines.auth.oauth.IssuerKeyFactory
import co.datapipelines.auth.oauth.IssuerSigningKeyRepository
import co.datapipelines.auth.oauth.IssuerSigningKeys
import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.PreparedIssuerKey
import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jwt.JWTClaimsSet
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Seals reversibly and binds the context, so a value under another key does not open. */
internal class ContextSealer : SecretSealer {
    @Volatile var failing = false

    override fun seal(
        plaintext: String,
        aad: String,
    ): ByteArray {
        check(!failing) { "the sealing key is unavailable" }
        return "$aad\n$plaintext".toByteArray()
    }

    override fun open(
        sealed: ByteArray,
        aad: String,
    ): String {
        val text = String(sealed)
        check(text.startsWith("$aad\n")) { "sealed under another context" }
        return text.removePrefix("$aad\n")
    }
}

/** The host evidence of the tests: what a verifier would have read from it, and whether it recognizes it at all. */
internal class ScriptedHostEvidence : IssuerKeyAuthorityVerifier {
    private val issued = ConcurrentHashMap.newKeySet<String>().apply { add(VALID) }

    @Volatile var operator = "host:alpha"

    @Volatile var shape: (VerifiedHostOperator) -> VerifiedHostOperator? = { it }

    override fun verify(
        authority: IssuerKeyAuthority,
        command: IssuerKeyCommand,
        now: Instant,
    ): VerifiedHostOperator? {
        if (authority.presented !in issued) return null
        return shape(
            operator(
                command = command,
                from = now.minusSeconds(WINDOW_SECONDS),
                until = now.plusSeconds(WINDOW_SECONDS),
                evidence = evidenceDigest(authority),
            ),
        )
    }

    /** Evidence the host makes anew for one call; it has nothing in common with any other. */
    fun fresh(): IssuerKeyAuthority = IssuerKeyAuthority("$VALID-${UUID.randomUUID()}").also { issued += it.presented }

    fun operator(
        command: IssuerKeyCommand,
        from: Instant,
        until: Instant,
        deployment: UUID = command.deploymentId,
        side: OauthSide = command.side,
        digest: ByteArray = command.digest(),
        kid: String = command.targetKid,
        revision: Long = command.expectedKeyRevision,
        action: IssuerKeyAction = command.action,
        evidence: ByteArray = ByteArray(32) { 7 },
    ) = VerifiedHostOperator(
        operatorRef = operator,
        deploymentId = deployment,
        side = side,
        action = action,
        targetKid = kid,
        expectedKeyRevision = revision,
        commandDigest = digest,
        evidenceDigest = evidence,
        validFrom = from,
        validUntil = until,
    )

    companion object {
        const val VALID = "verified-host-evidence"
        private const val WINDOW_SECONDS = 60L

        fun evidenceDigest(authority: IssuerKeyAuthority): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(authority.presented.toByteArray())
    }
}

/** One replica's issuer-key stores of [side] over [jdbc], with its own transactions and sealing. */
internal class IssuerKeyReplica(
    val jdbc: NamedParameterJdbcTemplate,
    val transactions: PlatformTransactionManager,
    side: OauthSide,
) {
    val sealer = ContextSealer()
    private val factory = IssuerKeyFactory(sealer, side)
    val repository = IssuerSigningKeyRepository(jdbc, side)
    val keys = IssuerSigningKeys(repository, factory)
    val stores = IssuerKeySide(repository, IssuerKeyCommandRepository(jdbc, side), factory)
    private val receipts = OauthRevocationRepository(jdbc, side)

    fun <T> tx(block: () -> T): T? = TransactionTemplate(transactions).execute { block() }

    fun lifecycle(
        assembly: WriteRecoveryAssembly,
        evidence: IssuerKeyAuthorityVerifier,
        deployment: UUID = DEPLOYMENT,
    ): IssuerSigningKeyLifecycle =
        assembly.issuerKeyLifecycle(
            IssuerKeyLifecycleSpec(
                deploymentId = deployment,
                sides = listOf(stores to receipts),
                verifier = evidence,
                transactionManager = transactions,
                audit = AuditLogger(jdbc, ObjectMapper()),
            ),
        )

    /** A mint as the token endpoint performs it: the key is opened and used in one transaction. */
    fun mint(
        seconds: Long = 900,
        first: PreparedIssuerKey? = keys.prepareFirst(),
    ): String? =
        tx {
            if (keys.openForMint(first)) keys.sign(claims(seconds))?.value else null
        }

    private fun claims(seconds: Long): JWTClaimsSet =
        JWTClaimsSet
            .Builder()
            .subject("synthetic")
            .expirationTime(Date.from(now().plusSeconds(seconds)))
            .build()

    fun now(): Instant =
        requireNotNull(
            jdbc.jdbcTemplate.queryForObject("SELECT clock_timestamp()", OffsetDateTime::class.java),
        ).toInstant()

    companion object {
        val DEPLOYMENT: UUID = UUID.fromString("70000000-0000-4000-8000-000000001239")

        fun clear(
            owner: JdbcTemplate = SharedPostgres.ownerJdbc,
            schema: String = "public",
        ) {
            listOf("oauth_issuer_key_commands", "oauth_grants", "oauth_signing_keys").forEach { owner.update("DELETE FROM $schema.$it") }
        }
    }
}
