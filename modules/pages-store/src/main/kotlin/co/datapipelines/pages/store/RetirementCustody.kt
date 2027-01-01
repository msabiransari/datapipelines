package co.datapipelines.pages.store

import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.Retirement
import co.datapipelines.pages.witness.WitnessCoordinates
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/** The isolation controller must establish the entire perimeter, independently of journal availability. */
internal class RetirementCustody(
    private val registry: Path,
    private val confirmIsolation: (EnrollmentRecord) -> IsolationVerification,
    private val publish: (RegistryPin) -> List<Path>,
) {
    /** Record the retiring generation before taking any step that can lose the prior deployment coordinates. */
    fun retire(
        expected: RegistryPin,
        subject: UUID,
        afterProgress: () -> Unit = {},
    ): Retirement {
        val observed = readForRetry(expected)
        val original = RegistryReader.verified(registry, observed)
        check(original.installation == subject)
        if (original.phase == EnrollmentPhase.RETIRED) {
            return distribute(observed).history.single { it.installation == subject }
        }
        val custodian = RegistryCustodian(registry)
        val closing =
            when (original.phase) {
                EnrollmentPhase.ACTIVE, EnrollmentPhase.ENROLLING -> custodian.update(observed) { it.retiring() }
                EnrollmentPhase.RETIRING -> observed
                EnrollmentPhase.RETIRED -> error("Retirement already recorded")
            }
        val closed = distribute(closing)
        afterProgress()
        val isolation = confirmIsolation(closed)
        val receipt = isolation.receipt(closed)
        val committed = custodian.update(closing) { it.retiring(receipt) }
        return distribute(committed).history.single { it.installation == subject }
    }

    /** With a stale external pin, only the two exact subsequent retirement steps may be replayed. */
    private fun readForRetry(expected: RegistryPin): RegistryPin {
        val bytes = Files.newInputStream(registry, NOFOLLOW_LINKS).use { it.readNBytes(LIMIT + 1) }
        val stored = RegistryCodec.decode(bytes)
        val observed = RegistryReader.pin(stored)
        if (observed == expected) return expected
        check(stored.phase == EnrollmentPhase.RETIRING || stored.phase == EnrollmentPhase.RETIRED)
        val complete = stored.phase == EnrollmentPhase.RETIRED
        val delta = Math.subtractExact(stored.generation, expected.generation)
        check(delta == 1L || (complete && delta == 2L))
        val prior =
            if (complete &&
                delta == 1L
            ) {
                listOf(EnrollmentPhase.RETIRING)
            } else {
                listOf(EnrollmentPhase.ACTIVE, EnrollmentPhase.ENROLLING)
            }
        val records = if (complete) stored.history.dropLast(1) else stored.history
        check(
            prior.any { phase ->
                val before =
                    EnrollmentRecord(
                        expected.generation,
                        stored.installation,
                        phase,
                        stored.mixedRouting,
                        stored.witness,
                        stored.bindings,
                        records,
                    )
                RegistryReader.pin(before) == expected
            },
        )
        return observed
    }

    private fun distribute(pin: RegistryPin): EnrollmentRecord {
        val copies = publish(pin)
        require(copies.isNotEmpty() && copies.distinct().size == copies.size)
        copies.forEach { RegistryReader.verified(it, pin) }
        return RegistryReader.verified(registry, pin)
    }

    private fun EnrollmentRecord.retiring(tombstone: Retirement? = null) =
        EnrollmentRecord(
            Math.incrementExact(generation),
            installation,
            if (tombstone == null) EnrollmentPhase.RETIRING else EnrollmentPhase.RETIRED,
            mixedRouting,
            witness,
            bindings,
            if (tombstone == null) history else history + tombstone,
        )

    private companion object {
        const val LIMIT = 1_048_576
    }
}

/** The custodian records a protected reference, never raw operational evidence, on the permanent receipt. */
internal class IsolationVerification(
    private val subject: UUID,
    private val operator: String,
    private val reason: String,
    private val proofReference: String,
    private val confirmedAt: Instant,
    private val receiptId: UUID,
    private val registry: RegistryPin,
    private val isolated: Set<UUID>,
) {
    fun receipt(closing: EnrollmentRecord): Retirement {
        check(closing.phase == EnrollmentPhase.RETIRING && closing.installation == subject)
        check(RegistryReader.pin(closing) == registry)
        check(operator.isNotBlank() && reason.isNotBlank() && proofReference.isNotBlank())
        val participants =
            closing.bindings.keys
                .filter { it.installationId == subject }
                .map { it.bindingId }
                .toSet()
        check(isolated == participants)
        return Retirement(subject, closing.witness, operator, reason, confirmedAt, proofReference, receiptId)
    }
}

internal fun Retirement.envelope(): String =
    WitnessCoordinates
        .encode(
            mapOf(
                "installation_id" to installation.toString(),
                "receipt_id" to receipt.toString(),
                "operator" to operator,
                "reason" to reason,
                "time" to time.toString(),
                "isolation_evidence" to isolationEvidence,
                "witness_target" to WitnessCoordinates.fields(target),
            ),
        ).decodeToString()
