package co.datapipelines.auth

import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

/**
 * Required AES-256-GCM sealing, version verification, and bounded key-rotation rewrap for MFA seeds
 * (#1237, dp-auth-spec §4, Security).
 *
 * Every seed is sealed with `AAD = memberId.toString()`. On read, the unsigned leading ciphertext
 * byte is verified against the persisted `encryption_key_version` BEFORE decryption; any mismatch
 * fails closed with [MfaSeedVersionMismatchException].
 */
class MfaSealer(
    private val secretSealer: SecretSealer,
) {
    data class SealedSeed(
        val ciphertext: ByteArray,
        val keyVersion: Int,
    ) {
        override fun toString(): String = "SealedSeed(keyVersion=$keyVersion, bytes=${ciphertext.size})"
    }

    data class RewrapSummary(
        val rewrapped: Int,
        val remaining: Int,
        val currentKeyVersion: Int,
    )

    /** Seals [base32Seed] with `AAD = memberId.toString()` and verifies the leading version byte. */
    fun seal(
        memberId: UUID,
        base32Seed: String,
    ): SealedSeed {
        val sealed = secretSealer.seal(base32Seed, memberId.toString())
        val version = extractLeadingVersion(sealed)
        val expected = secretSealer.currentKeyVersion()
        if (version != expected) {
            throw MfaSeedVersionMismatchException(
                "Sealed MFA seed leading version $version does not match current key version $expected",
            )
        }
        return SealedSeed(sealed, version)
    }

    /** Verifies [expectedVersion] against the leading byte of [sealed], then decrypts with `AAD = memberId`. */
    fun open(
        memberId: UUID,
        sealed: ByteArray,
        expectedVersion: Int,
    ): String {
        val leading = extractLeadingVersion(sealed)
        if (leading != expectedVersion) {
            throw MfaSeedVersionMismatchException(
                "Stored MFA seed version mismatch: column=$expectedVersion leadingByte=$leading",
            )
        }
        return secretSealer.open(sealed, memberId.toString())
    }

    /**
     * Bounded operator maintenance operation: rewraps up to [batchLimit] active MFA seeds whose
     * stored version differs from [SecretSealer.currentKeyVersion], verifying both version bytes
     * and round-trip decryptability before committing each row.
     */
    fun rewrapBatch(
        repository: MfaRepository,
        tx: TransactionTemplate,
        batchLimit: Int = DEFAULT_REWRAP_BATCH,
        clock: () -> Instant = Instant::now,
    ): RewrapSummary {
        require(batchLimit in 1..MAX_REWRAP_BATCH) {
            "batchLimit must be in 1..$MAX_REWRAP_BATCH (got $batchLimit)"
        }
        val currentVersion = secretSealer.currentKeyVersion()
        val rewrapped =
            tx.execute {
                val rows = repository.findActiveFactorsForRewrap(currentVersion, batchLimit)
                var count = 0
                val now = clock()
                for (row in rows) {
                    val existingSealed = checkNotNull(row.secretSealed) { "Active authenticator missing sealed seed" }
                    val existingVersion = checkNotNull(row.encryptionKeyVersion) { "Active authenticator missing key version" }
                    val plaintext = open(row.memberId, existingSealed, existingVersion)
                    val fresh = seal(row.memberId, plaintext)
                    val verified = open(row.memberId, fresh.ciphertext, fresh.keyVersion)
                    check(verified == plaintext) { "Rewrapped MFA seed failed round-trip decrypt verification" }
                    if (repository.updateRewrappedSeed(row.memberId, fresh.ciphertext, fresh.keyVersion, now)) {
                        count++
                    }
                }
                count
            } ?: 0
        val remaining = repository.countActiveFactorsNeedingRewrap(currentVersion)
        return RewrapSummary(rewrapped = rewrapped, remaining = remaining, currentKeyVersion = currentVersion)
    }

    private fun extractLeadingVersion(sealed: ByteArray): Int {
        if (sealed.isEmpty()) {
            throw MfaSeedVersionMismatchException("Sealed MFA seed is empty")
        }
        val version = sealed[0].toInt() and BYTE_MASK
        if (version !in MIN_KEY_VERSION..MAX_KEY_VERSION) {
            throw MfaSeedVersionMismatchException("Sealed MFA seed leading version $version is out of range 1..255")
        }
        return version
    }

    companion object {
        const val DEFAULT_REWRAP_BATCH = 100
        const val MAX_REWRAP_BATCH = 1_000
        private const val BYTE_MASK = 0xFF
        private const val MIN_KEY_VERSION = 1
        private const val MAX_KEY_VERSION = 255
    }
}
