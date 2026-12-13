package co.datapipelines.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.jupiter.api.Test
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionTemplate
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Unit tests for [MfaSealer] (#1237, dp-auth-spec §4): AES-256-GCM sealing with `AAD = memberId`,
 * version-byte mismatch refusal, cross-member AAD tamper refusal, and bounded `rewrapBatch`.
 * Every `rewrapBatch` case pins the run's order (#1237 r8 D5): close expired older-key setups,
 * then walk, then count, the count taking no clock.
 */
class MfaSealerTest {
    private val keyV1 = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val keyV2 = ByteArray(32).also { SecureRandom().nextBytes(it) }

    @Test
    fun `seals and opens with memberId AAD and refuses wrong memberId or tampered version byte`() {
        val sealer = MfaSealer(versionedSealer(currentVersion = 1))
        val memberA = UUID.randomUUID()
        val memberB = UUID.randomUUID()
        val seed = TotpEngine.generateBase32Seed()

        val sealed = sealer.seal(memberA, seed)
        sealed.keyVersion shouldBe 1
        sealer.open(memberA, sealed.ciphertext, 1) shouldBe seed

        shouldThrow<Exception> { sealer.open(memberB, sealed.ciphertext, 1) }

        shouldThrow<MfaSeedVersionMismatchException> {
            sealer.open(memberA, sealed.ciphertext, 2)
        }
        val tampered = sealed.ciphertext.copyOf().also { it[0] = 2 }
        shouldThrow<MfaSeedVersionMismatchException> {
            sealer.open(memberA, tampered, 1)
        }
    }

    @Test
    fun `rewrapBatch rewraps old key versions to the current version, one row per transaction`() {
        val v1Sealer = MfaSealer(versionedSealer(currentVersion = 1))
        val v2Sealer = MfaSealer(versionedSealer(currentVersion = 2))
        val memberId = UUID.randomUUID()
        val seed = TotpEngine.generateBase32Seed()
        val row = activeRow(memberId, v1Sealer.seal(memberId, seed).ciphertext)

        val repo = mockk<MfaRepository>()
        val captured = mutableListOf<ByteArray>()
        every { repo.lockNextActiveFactorForRewrap(2, null) } returns row
        every { repo.lockNextActiveFactorForRewrap(2, memberId) } returns null
        every { repo.updateRewrappedSeed(memberId, any(), 2, NOW) } answers {
            captured += secondArg<ByteArray>()
            true
        }
        every { repo.closeExpiredOldKeySetups(2, NOW) } returns 1
        every { repo.countSeedsNeedingRewrap(2) } returns MfaRepository.RewrapCounts(activeRemaining = 0, pendingSetups = 0)
        val tx = CountingTx()

        val summary = v2Sealer.rewrapBatch(repo, tx, batchLimit = 10, clock = { NOW })

        summary shouldBe
            MfaSealer.RewrapSummary(rewrapped = 1, remaining = 0, pendingSetups = 0, currentKeyVersion = 2, closedSetups = 1)
        captured.size shouldBe 1
        (captured.single()[0].toInt() and 0xFF) shouldBe 2
        v2Sealer.open(memberId, captured.single(), 2) shouldBe seed
        // One transaction for the close step, one per row, one that found no candidate.
        tx.transactions shouldBe 3
        tx.rollbacks shouldBe 0
        verifyOrder {
            repo.closeExpiredOldKeySetups(2, NOW)
            repo.lockNextActiveFactorForRewrap(2, null)
            repo.countSeedsNeedingRewrap(2)
        }
    }

    @Test
    fun `rewrapBatch passes over a corrupt first row, rolls it back alone and rewraps the rows after it`() {
        val v1Sealer = MfaSealer(versionedSealer(currentVersion = 1))
        val v2Sealer = MfaSealer(versionedSealer(currentVersion = 2))
        val (corruptId, goodB, goodC) = List(3) { UUID.randomUUID() }.sorted()
        val seedB = TotpEngine.generateBase32Seed()
        val seedC = TotpEngine.generateBase32Seed()
        val corrupt = activeRow(corruptId, v1Sealer.seal(corruptId, seedB).ciphertext.also { it[0] = 9 })

        val repo = mockk<MfaRepository>()
        val written = mutableMapOf<UUID, ByteArray>()
        every { repo.lockNextActiveFactorForRewrap(2, null) } returns corrupt
        every { repo.lockNextActiveFactorForRewrap(2, corruptId) } returns activeRow(goodB, v1Sealer.seal(goodB, seedB).ciphertext)
        every { repo.lockNextActiveFactorForRewrap(2, goodB) } returns activeRow(goodC, v1Sealer.seal(goodC, seedC).ciphertext)
        every { repo.lockNextActiveFactorForRewrap(2, goodC) } returns null
        every { repo.updateRewrappedSeed(any(), any(), 2, NOW) } answers {
            written[firstArg()] = secondArg()
            true
        }
        every { repo.closeExpiredOldKeySetups(2, NOW) } returns 0
        every { repo.countSeedsNeedingRewrap(2) } returns MfaRepository.RewrapCounts(activeRemaining = 1, pendingSetups = 2)
        val tx = CountingTx()

        val summary = v2Sealer.rewrapBatch(repo, tx, batchLimit = 10, clock = { NOW })

        summary.rewrapped shouldBe 2
        summary.remaining shouldBe 1
        summary.pendingSetups shouldBe 2
        summary.closedSetups shouldBe 0
        verifyOrder {
            repo.closeExpiredOldKeySetups(2, NOW)
            repo.lockNextActiveFactorForRewrap(2, null)
            repo.countSeedsNeedingRewrap(2)
        }
        summary.failures shouldBe listOf(MfaSealer.RewrapFailure(corruptId, "MfaSeedVersionMismatchException"))
        written.keys shouldBe setOf(goodB, goodC)
        v2Sealer.open(goodB, written.getValue(goodB), 2) shouldBe seedB
        v2Sealer.open(goodC, written.getValue(goodC), 2) shouldBe seedC
        verify(exactly = 0) { repo.updateRewrappedSeed(corruptId, any(), any(), any()) }
        tx.rollbacks shouldBe 1
    }

    @Test
    fun `rewrapBatch stops after batchLimit rewrapped rows or batchLimit failed rows`() {
        val v1Sealer = MfaSealer(versionedSealer(currentVersion = 1))
        val v2Sealer = MfaSealer(versionedSealer(currentVersion = 2))
        val ids = List(4) { UUID.randomUUID() }.sorted()
        val good = ids.associateWith { activeRow(it, v1Sealer.seal(it, TotpEngine.generateBase32Seed()).ciphertext) }
        val bad = ids.associateWith { activeRow(it, byteArrayOf(9, 1, 2)) }

        fun walk(rows: Map<UUID, MemberAuthenticator>): Pair<MfaSealer.RewrapSummary, MfaRepository> {
            val repo = mockk<MfaRepository>()
            every { repo.lockNextActiveFactorForRewrap(2, null) } returns rows.getValue(ids[0])
            ids.zipWithNext().forEach { (prev, next) ->
                every { repo.lockNextActiveFactorForRewrap(2, prev) } returns rows.getValue(next)
            }
            every { repo.updateRewrappedSeed(any(), any(), 2, NOW) } returns true
            every { repo.closeExpiredOldKeySetups(2, NOW) } returns 3
            every { repo.countSeedsNeedingRewrap(2) } returns MfaRepository.RewrapCounts(activeRemaining = 2, pendingSetups = 0)
            return v2Sealer.rewrapBatch(repo, CountingTx(), batchLimit = 2, clock = { NOW }) to repo
        }

        val (okSummary, okRepo) = walk(good)
        okSummary.rewrapped shouldBe 2
        okSummary.closedSetups shouldBe 3
        verify(exactly = 0) { okRepo.lockNextActiveFactorForRewrap(2, ids[1]) }
        verifyOrder {
            okRepo.closeExpiredOldKeySetups(2, NOW)
            okRepo.lockNextActiveFactorForRewrap(2, null)
            okRepo.countSeedsNeedingRewrap(2)
        }

        val (badSummary, badRepo) = walk(bad)
        badSummary.rewrapped shouldBe 0
        badSummary.failures.map { it.memberId } shouldBe ids.take(2)
        verify(exactly = 0) { badRepo.lockNextActiveFactorForRewrap(2, ids[1]) }
    }

    private fun activeRow(
        memberId: UUID,
        sealed: ByteArray,
    ) = MemberAuthenticator(
        memberId = memberId,
        status = MfaFactorStatus.ACTIVE,
        epoch = 1,
        secretSealed = sealed,
        encryptionKeyVersion = 1,
        lastAcceptedStep = 0L,
        enrolledAt = NOW,
        resetAt = null,
        createdAt = NOW,
        updatedAt = NOW,
    )

    private fun versionedSealer(currentVersion: Int): SecretSealer =
        object : SecretSealer {
            private val keys = mapOf(1 to keyV1, 2 to keyV2)
            private val random = SecureRandom()

            override fun currentKeyVersion(): Int = currentVersion

            override fun seal(
                plaintext: String,
                aad: String,
            ): ByteArray {
                val nonce = ByteArray(12).also { random.nextBytes(it) }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.getValue(currentVersion), "AES"), GCMParameterSpec(128, nonce))
                cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
                val out = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
                return ByteArray(1 + nonce.size + out.size).apply {
                    this[0] = currentVersion.toByte()
                    System.arraycopy(nonce, 0, this, 1, nonce.size)
                    System.arraycopy(out, 0, this, 1 + nonce.size, out.size)
                }
            }

            override fun open(
                sealed: ByteArray,
                aad: String,
            ): String {
                val version = sealed[0].toInt() and 0xFF
                val key = keys[version] ?: error("Unknown key version $version")
                val nonce = sealed.copyOfRange(1, 13)
                val body = sealed.copyOfRange(13, sealed.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
                return String(cipher.doFinal(body), Charsets.UTF_8)
            }
        }

    /** Runs each callback at once, counting transactions and rollback-only marks. */
    private class CountingTx : TransactionTemplate() {
        var transactions = 0
        var rollbacks = 0

        override fun <T> execute(action: TransactionCallback<T>): T? {
            transactions++
            val status = mockk<TransactionStatus>(relaxed = true)
            every { status.setRollbackOnly() } answers { rollbacks++ }
            return action.doInTransaction(status)
        }
    }

    private companion object {
        val NOW: Instant = Instant.parse("2026-12-11T12:00:00Z")
    }
}
