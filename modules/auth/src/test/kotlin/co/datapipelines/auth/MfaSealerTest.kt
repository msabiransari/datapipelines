package co.datapipelines.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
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
    fun `rewrapBatch rewraps old key versions to current version and refuses corrupt rows`() {
        val v1Sealer = MfaSealer(versionedSealer(currentVersion = 1))
        val v2Sealer = MfaSealer(versionedSealer(currentVersion = 2))
        val memberId = UUID.randomUUID()
        val seed = TotpEngine.generateBase32Seed()
        val sealedV1 = v1Sealer.seal(memberId, seed)
        val now = Instant.parse("2026-12-11T12:00:00Z")
        val row =
            MemberAuthenticator(
                memberId = memberId,
                status = MfaFactorStatus.ACTIVE,
                epoch = 1,
                secretSealed = sealedV1.ciphertext,
                encryptionKeyVersion = 1,
                lastAcceptedStep = 0L,
                enrolledAt = now,
                resetAt = null,
                createdAt = now,
                updatedAt = now,
            )

        val repo = mockk<MfaRepository>()
        val captured = mutableListOf<ByteArray>()
        every { repo.findActiveFactorsForRewrap(2, 10) } returns listOf(row)
        every { repo.updateRewrappedSeed(memberId, any(), 2, now) } answers {
            captured += secondArg<ByteArray>()
            true
        }
        every { repo.countActiveFactorsNeedingRewrap(2) } returns 0

        val summary = v2Sealer.rewrapBatch(repo, immediateTx(), batchLimit = 10, clock = { now })

        summary shouldBe MfaSealer.RewrapSummary(rewrapped = 1, remaining = 0, currentKeyVersion = 2)
        captured.size shouldBe 1
        (captured.single()[0].toInt() and 0xFF) shouldBe 2
        v2Sealer.open(memberId, captured.single(), 2) shouldBe seed

        val corrupt = row.copy(secretSealed = sealedV1.ciphertext.copyOf().also { it[0] = 9 })
        every { repo.findActiveFactorsForRewrap(2, 10) } returns listOf(corrupt)
        shouldThrow<MfaSeedVersionMismatchException> {
            v2Sealer.rewrapBatch(repo, immediateTx(), batchLimit = 10, clock = { now })
        }
        verify(exactly = 1) { repo.updateRewrappedSeed(memberId, any(), 2, now) }
    }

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

    private fun immediateTx(): TransactionTemplate {
        val status = mockk<TransactionStatus>(relaxed = true)
        return object : TransactionTemplate() {
            override fun <T> execute(action: TransactionCallback<T>): T? = action.doInTransaction(status)
        }
    }
}
