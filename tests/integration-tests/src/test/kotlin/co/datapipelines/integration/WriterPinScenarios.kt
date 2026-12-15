package co.datapipelines.integration

import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.application.admission.WriterFixtureControls
import co.datapipelines.application.admission.WriterHandoffBarrier
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriterCompatibilityStatus
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

/** The verified writer is the one written to, whatever is repointed or swapped, and whenever (#1285 §A.3). */
internal class WriterPinScenarios(
    contractHarness: WriteAdmissionContractHarness,
) {
    private val harness = contractHarness

    private val altUrl: String get() = harness.altWriterContainer.jdbcUrl

    /** An endpoint swapped after an activation with no explicit identity pin closes the writer, and it stays closed. */
    fun verifySwapClosesActivation() {
        harness.withScenario {
            val admitted = admit("pin-swap-activation")
            controls.physicalJdbcUrl = altUrl
            repeat(2) { activationStatus() shouldBe WriterCompatibilityStatus.INCOMPATIBLE }

            harness.leaseCounter.set(0)
            assertRefused(admitted, "writer_activation_closed")
            harness.leaseCounter.get() shouldBe 0
            assertNothingWritten(admitted)
            assertAltUntouched()

            controls.physicalJdbcUrl = null
            assertRefused(admitted, "writer_activation_closed")
            activationStatus() shouldBe WriterCompatibilityStatus.OK
            assertUsable("pin-swap-restored")
        }
    }

    /** The same swap with no new activation in between is caught on the leased connection itself. */
    fun verifySwapBehindPool() {
        harness.withScenario {
            val admitted = admit("pin-swap-pool")
            controls.physicalJdbcUrl = altUrl
            val reason = "writer_database_identity_changed"
            settle(admitted) shouldBe WriterSettlementOutcome.Quarantined(reason)
            lookup(admitted) shouldBe WriterLookupOutcome.Quarantined(reason)
            write(admitted) shouldBe SettledWriteExecutionOutcome.Unavailable(admitted.record.decisionId, reason = reason)
            callbacks.get() shouldBe 0
            assertNothingWritten(admitted)
            assertAltUntouched()
        }
    }

    /** A registration or binding repointed before the lease is refused without connecting anywhere. */
    fun verifyRepointBeforeLease() {
        for (repoint in repoints()) {
            harness.withScenario {
                val admitted = admit("pin-repoint-before")
                harness.leaseCounter.set(0)
                repoint(controls)
                assertRefused(admitted, "writer_registration_changed")
                harness.leaseCounter.get() shouldBe 0
                assertNothingWritten(admitted)
                assertAltUntouched()
            }
        }
    }

    /** A repoint in the window between verification and use is refused on the original connection, its only lease. */
    fun verifyRepointAtHandoff() {
        for (repoint in repoints()) {
            val controls = WriterFixtureControls()
            val barrier = SwitchableBarrier()
            harness.withScenario(controls = controls, barrier = barrier) {
                val admitted = admit("pin-repoint-handoff")
                val reset = {
                    controls.registeredJdbcUrl = null
                    controls.boundRegistrationName = null
                    harness.leaseCounter.set(0)
                }
                barrier.onVerified = { repoint(controls) }

                reset()
                settle(admitted) shouldBe WriterSettlementOutcome.WriterUnavailable("writer_registration_changed")
                harness.leaseCounter.get() shouldBe 1
                reset()
                lookup(admitted) shouldBe WriterLookupOutcome.WriterUnavailable("writer_registration_changed")
                harness.leaseCounter.get() shouldBe 1
                reset()
                write(admitted).shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()
                harness.leaseCounter.get() shouldBe 1

                barrier.onVerified = {}
                barrier.onClaim = { repoint(controls) }
                reset()
                write(admitted) shouldBe
                    SettledWriteExecutionOutcome.Unavailable(admitted.record.decisionId, reason = "writer_registration_changed")
                harness.leaseCounter.get() shouldBe 1

                callbacks.get() shouldBe 0
                assertNothingWritten(admitted)
                assertAltUntouched()
            }
        }
    }

    /** A writer nobody activated or pinned is refused, and refusing it does not adopt it. */
    fun verifyUnpinnedWriterIsRefused() {
        harness.withScenario(activateOnCreate = false) {
            val admitted = admit("pin-missing")
            repeat(2) { assertRefused(admitted, "writer_pin_missing") }
            harness.leaseCounter.get() shouldBe 0
            assertNothingWritten(admitted)
        }
    }

    private fun WriteAdmissionScenario.assertRefused(
        admitted: WriteAdmissionOutcome.Admitted,
        reason: String,
    ) {
        settle(admitted) shouldBe WriterSettlementOutcome.WriterUnavailable(reason)
        lookup(admitted) shouldBe WriterLookupOutcome.WriterUnavailable(reason)
        write(admitted) shouldBe SettledWriteExecutionOutcome.Unavailable(admitted.record.decisionId, reason = reason)
        callbacks.get() shouldBe 0
    }

    private fun assertAltUntouched() {
        for (table in listOf("dp_settlement.receipts", "app_settings", "domain_audit")) {
            harness.countWriterTable(table, container = harness.altWriterContainer) shouldBe 0L
        }
    }

    private fun repoints(): List<(WriterFixtureControls) -> Unit> =
        listOf(
            { it.registeredJdbcUrl = altUrl },
            {
                it.otherRegistrations[ALT_REGISTRATION] = altUrl
                it.boundRegistrationName = ALT_REGISTRATION
            },
        )

    private companion object {
        const val ALT_REGISTRATION = "writer_pg_alt_1285"
    }
}

/** Barrier whose two pause points a scenario can set while the fixture is in use. */
internal class SwitchableBarrier : WriterHandoffBarrier {
    @Volatile
    var onVerified: () -> Unit = {}

    @Volatile
    var onClaim: () -> Unit = {}

    override fun afterVerification(datasourceId: String) = onVerified()

    override fun beforeClaim(decisionId: java.util.UUID) = onClaim()
}
