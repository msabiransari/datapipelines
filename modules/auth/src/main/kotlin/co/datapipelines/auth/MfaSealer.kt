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

    /**
     * One rewrap run (#1237 r2 C4). [failures] names each row that could not be opened, resealed or
     * verified; it was rolled back alone and passed over. Rows counted in [rewrapped] stay rewrapped.
     * [closedSetups] is how many expired older-key setups the run closed before its walk (r8 D2);
     * the command does not print it.
     */
    data class RewrapSummary(
        val rewrapped: Int,
        val remaining: Int,
        val pendingSetups: Int,
        val currentKeyVersion: Int,
        val closedSetups: Int,
        val failures: List<RewrapFailure> = emptyList(),
    )

    /** A row the run passed over: its member and the failure's class name — never a seed, ciphertext or key. */
    data class RewrapFailure(
        val memberId: UUID,
        val failureClass: String,
    )

    private sealed interface RowOutcome {
        data class Rewrapped(
            val memberId: UUID,
        ) : RowOutcome

        data class Unchanged(
            val memberId: UUID,
        ) : RowOutcome

        data class Failed(
            val failure: RewrapFailure,
        ) : RowOutcome

        data object NoCandidate : RowOutcome
    }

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
     * Bounded operator maintenance operation (#1237 r2 C4): rewraps active MFA seeds whose stored
     * version differs from [SecretSealer.currentKeyVersion], ONE TRANSACTION PER ROW. Each row is
     * locked, re-checked (still `ACTIVE`, still on an old version), opened, resealed, verified by a
     * round-trip decrypt and updated. A row whose open, seal or verification fails is rolled back
     * alone, recorded in [RewrapSummary.failures] and passed over: the walk is a keyset in
     * `member_id` order, so a failed row is not selected again in the same run. A database failure
     * is not a row failure — it propagates and aborts the run.
     *
     * The run stops after [batchLimit] rewrapped rows, [batchLimit] failed rows, or when no
     * candidate is left.
     *
     * Order inside one run (#1237 r8 D5): close, walk, count. First, in its own transaction,
     * [MfaRepository.closeExpiredOldKeySetups] closes older-key setups that expired more than a
     * minute ago, waiting for one a completion holds; a setup that completes during that wait is
     * then rewrapped by the same run's walk. The count runs last and reads no clock.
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
        val closedSetups = tx.execute { repository.closeExpiredOldKeySetups(currentVersion, clock()) } ?: 0
        var rewrapped = 0
        val failures = mutableListOf<RewrapFailure>()
        var after: UUID? = null
        while (rewrapped < batchLimit && failures.size < batchLimit) {
            val cursor = after
            val outcome =
                tx.execute { status ->
                    rewrapNextRow(repository, currentVersion, cursor, clock()) { status.setRollbackOnly() }
                } ?: RowOutcome.NoCandidate
            after =
                when (outcome) {
                    RowOutcome.NoCandidate -> break
                    is RowOutcome.Rewrapped -> outcome.memberId.also { rewrapped++ }
                    is RowOutcome.Unchanged -> outcome.memberId
                    is RowOutcome.Failed -> outcome.failure.memberId.also { failures += outcome.failure }
                }
        }
        val counts = repository.countSeedsNeedingRewrap(currentVersion)
        return RewrapSummary(
            rewrapped = rewrapped,
            remaining = counts.activeRemaining,
            pendingSetups = counts.pendingSetups,
            currentKeyVersion = currentVersion,
            closedSetups = closedSetups,
            failures = failures,
        )
    }

    // A row's open/seal/verify can fail with a version mismatch, an AEAD tag failure, a missing
    // column or a round-trip mismatch; each is that row's failure (C4). Database access is outside
    // the catch, so a DataAccessException still aborts the run.
    @Suppress("TooGenericExceptionCaught")
    private fun rewrapNextRow(
        repository: MfaRepository,
        currentVersion: Int,
        after: UUID?,
        now: Instant,
        rollback: () -> Unit,
    ): RowOutcome {
        val row = repository.lockNextActiveFactorForRewrap(currentVersion, after) ?: return RowOutcome.NoCandidate
        val fresh =
            try {
                rewrapSeed(row)
            } catch (e: Exception) {
                rollback()
                return RowOutcome.Failed(RewrapFailure(row.memberId, e.javaClass.simpleName))
            }
        return if (repository.updateRewrappedSeed(row.memberId, fresh.ciphertext, fresh.keyVersion, now)) {
            RowOutcome.Rewrapped(row.memberId)
        } else {
            RowOutcome.Unchanged(row.memberId)
        }
    }

    private fun rewrapSeed(row: MemberAuthenticator): SealedSeed {
        val existingSealed = checkNotNull(row.secretSealed) { "Active authenticator missing sealed seed" }
        val existingVersion = checkNotNull(row.encryptionKeyVersion) { "Active authenticator missing key version" }
        val plaintext = open(row.memberId, existingSealed, existingVersion)
        val fresh = seal(row.memberId, plaintext)
        val verified = open(row.memberId, fresh.ciphertext, fresh.keyVersion)
        check(verified == plaintext) { "Rewrapped MFA seed failed round-trip decrypt verification" }
        return fresh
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
