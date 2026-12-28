package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.MetadataMarker
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessEntry
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WorkspacePrefix
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Installed-executable operator matrix across both witness backends (r2 P-12 in full).
 * First test-only commit on unchanged base; re-run against the P4 distribution after build.
 */
class PagesOperatorMatrixTest {
    @ParameterizedTest(name = "{0}")
    @EnumSource(MatrixWitnessBackend::class)
    fun operatorCommandStateMatrix(
        backend: MatrixWitnessBackend,
        @TempDir temp: Path,
    ) {
        OperatorMatrixFixture(backend, temp).use { fx ->
            verifyVirginColumn(fx)
            verifyActiveColumn(fx)
            verifyRetiredColumn(fx)
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(MatrixWitnessBackend::class)
    fun holdAcknowledgedOnBothPeers(
        backend: MatrixWitnessBackend,
        @TempDir temp: Path,
    ) {
        OperatorMatrixFixture(backend, temp).use { fx ->
            enrollAndActivate(fx)
            val scope = fx.seedSettledMember(UUID.randomUUID())

            val first = fx.runCli(listOf("hold", "--workspace", scope.workspaceId.toString()))
            first.exitCode shouldBe 0
            first.stderr shouldBe ""
            val firstGen = WitnessCoordinates.document(first.stdout.toByteArray())["hold_generation"] as String

            val peer1Before = fx.verifyPeer(fx.peer1, scope)
            val peer2Before = fx.verifyPeer(fx.peer2, scope)
            peer1Before.state shouldBe WorkspacePrefix.State.HELD
            peer2Before.state shouldBe WorkspacePrefix.State.HELD
            peer1Before.holdGeneration.toString() shouldBe firstGen
            peer2Before.holdGeneration.toString() shouldBe firstGen

            // Fresh operator process + fresh peer verification (restarted operator & both peers)
            val second = fx.runCli(listOf("hold", "--workspace", scope.workspaceId.toString()))
            second.exitCode shouldBe 0
            second.stderr shouldBe ""
            second.stdout shouldBe first.stdout
            fx.verifyPeer(fx.peer1, scope).holdGeneration.toString() shouldBe firstGen
            fx.verifyPeer(fx.peer2, scope).holdGeneration.toString() shouldBe firstGen
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(MatrixWitnessBackend::class)
    fun restoreWitnessResumesHeld(
        backend: MatrixWitnessBackend,
        @TempDir temp: Path,
    ) {
        OperatorMatrixFixture(backend, temp).use { fx ->
            val pin = enrollAndActivate(fx)
            val scope = fx.seedSettledMember(UUID.randomUUID())
            val priorHead = fx.readWitnessHead().head

            // Unchanged epoch E0 on intact journal refuses with no barrier
            val sameEpoch = fx.runCli(listOf("restore-witness", "--installation", fx.installation.toString()))
            assertRefusal(sameEpoch, "page.recovery_hold")
            fx.readWitnessHead().head shouldBe priorHead

            // Fenced reconstruction authority (E1 = E0 + 1), stopped externally via JDI between barriers
            fx.writeActiveAuthority(pin, epoch = 2L)
            val (incomplete, _) = fx.interruptRestoreWitnessWithJdi()
            val fence = checkNotNull(decodeBarrier(incomplete))
            fence["complete"] shouldBe false
            fence["new_fence"] shouldBe 2L
            fence["original_digest"] shouldBe priorHead.digest
            val holdGeneration = UUID.fromString(fence["rebuild"] as String)

            // Unchanged E0 after first barrier is durable still refuses with no second barrier
            fx.writeActiveAuthority(pin, epoch = 1L)
            val staleRetry = fx.runCli(listOf("restore-witness", "--installation", fx.installation.toString()))
            assertRefusal(staleRetry, "page.recovery_hold")
            fx.readWitnessHead().head shouldBe incomplete.head

            // Exact retry with E1 completes original generation once
            fx.writeActiveAuthority(pin, epoch = 2L)
            val resumed = fx.runCli(listOf("restore-witness", "--installation", fx.installation.toString()))
            resumed.exitCode shouldBe 0
            resumed.stderr shouldBe ""
            val reply = WitnessCoordinates.document(resumed.stdout.toByteArray())
            reply["hold_generation"] shouldBe holdGeneration.toString()
            reply["epoch"] shouldBe 2L
            reply["original_head"] shouldBe priorHead.digest
            val completeHead = fx.readWitnessHead()
            reply["verified_head"] shouldBe completeHead.head.digest
            decodeBarrier(completeHead) shouldBe (fence + ("complete" to true))
            fx.replayEntries().count { decodeBarrier(it) != null } shouldBe 2

            // Before custodian publishes E1 peer receipts: hold refuses and peer is not admitted
            val holdBeforeReceipts = fx.runCli(listOf("hold", "--workspace", scope.workspaceId.toString()))
            assertRefusal(holdBeforeReceipts, "page.recovery_hold")
            shouldThrow<IllegalStateException> { fx.verifyPeer(fx.peer1, scope) }

            // After custodian publishes E1 peer receipts: hold acknowledges original generation & both peers admit
            fx.publishPeerReceipts(pin, epoch = 2L)
            val holdAfterReceipts = fx.runCli(listOf("hold", "--workspace", scope.workspaceId.toString()))
            holdAfterReceipts.exitCode shouldBe 0
            WitnessCoordinates.document(holdAfterReceipts.stdout.toByteArray())["hold_generation"] shouldBe holdGeneration.toString()
            fx.verifyPeer(fx.peer1, scope).holdGeneration shouldBe holdGeneration
            fx.verifyPeer(fx.peer2, scope).holdGeneration shouldBe holdGeneration
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(MatrixWitnessBackend::class)
    fun retireResumesWithOriginalReceipt(
        backend: MatrixWitnessBackend,
        @TempDir temp: Path,
    ) {
        OperatorMatrixFixture(backend, temp).use { fx ->
            enrollAndActivate(fx)
            val argv = listOf("retire", "--installation", fx.installation.toString())

            // Isolation not verifiable -> exit 1 recovery_hold, registry stays RETIRING
            val first = fx.runCli(argv)
            assertRefusal(first, "page.recovery_hold")
            val retiring = RegistryCodec.decode(Files.readAllBytes(fx.registry))
            retiring.phase shouldBe EnrollmentPhase.RETIRING
            retiring.generation shouldBe 3L
            Files.readAllBytes(fx.peer1).contentEquals(Files.readAllBytes(fx.registry)) shouldBe true
            Files.readAllBytes(fx.peer2).contentEquals(Files.readAllBytes(fx.registry)) shouldBe true

            // Make isolation verifiable -> exit 0 with receipt
            val receiptId = UUID.randomUUID()
            fx.writeIsolationEvidence(fx.currentPin(), receiptId = receiptId, revoked = true)
            val second = fx.runCli(argv)
            second.exitCode shouldBe 0
            second.stderr shouldBe ""
            WitnessCoordinates.document(second.stdout.toByteArray())["receipt_id"] shouldBe receiptId.toString()
            val retiredBytes = Files.readAllBytes(fx.registry)
            RegistryCodec.decode(retiredBytes).phase shouldBe EnrollmentPhase.RETIRED

            // Exact third dispatch without isolation file -> exit 0 with identical receipt bytes
            fx.removeIsolationEvidence()
            val third = fx.runCli(argv)
            third.exitCode shouldBe 0
            third.stderr shouldBe ""
            third.stdout shouldBe second.stdout
            Files.readAllBytes(fx.registry).contentEquals(retiredBytes) shouldBe true
        }
    }

    private fun verifyVirginColumn(fx: OperatorMatrixFixture) {
        val ws = UUID.randomUUID()
        MatrixMetadataDb.seedWorkspace(ws)
        assertRefusal(fx.runCli(listOf("hold", "--workspace", ws.toString())), "page.enrollment_required")
        assertRefusal(fx.runCli(listOf("restore-witness", "--installation", fx.installation.toString())), "page.enrollment_required")
        assertRefusal(fx.runCli(listOf("retire", "--installation", fx.installation.toString())), "page.enrollment_required")

        // Interrupted enrollment before activation leaves attempt/ENROLLING, resumed under original attempt
        val interrupted = fx.runCli(listOf("enroll", "--installation", fx.installation.toString()))
        assertRefusal(interrupted, "page.unavailable")
        val attemptFile = fx.registry.resolveSibling("${fx.registry.fileName}.attempt.json")
        val attemptId =
            if (Files.exists(attemptFile)) {
                WitnessCoordinates.document(Files.readAllBytes(attemptFile))["attempt_id"] as String
            } else {
                null
            }
        RegistryCodec.decode(Files.readAllBytes(fx.registry)).phase shouldBe EnrollmentPhase.ENROLLING

        val enrolled = fx.enrollWithSocket()
        enrolled.exitCode shouldBe 0
        enrolled.stderr shouldBe ""
        WitnessCoordinates.document(enrolled.stdout.toByteArray())["installation_id"] shouldBe fx.installation.toString()
        val head = fx.readWitnessHead()
        head.kind shouldBe WitnessKind.ENROLL
        if (attemptId != null) {
            WitnessCoordinates.document(head.payload)["attempt_id"] shouldBe attemptId
        }
        val activePin = fx.currentPin()
        activePin.generation shouldBe 2L
        Files.readAllBytes(fx.peer1).contentEquals(Files.readAllBytes(fx.registry)) shouldBe true
        Files.readAllBytes(fx.peer2).contentEquals(Files.readAllBytes(fx.registry)) shouldBe true
        fx.writeActiveAuthority(activePin, epoch = 1L)
    }

    private fun verifyActiveColumn(fx: OperatorMatrixFixture) {
        val repeatEnroll = fx.runCli(listOf("enroll", "--installation", fx.installation.toString()))
        repeatEnroll.exitCode shouldBe 1
        repeatEnroll.stdout shouldBe ""
        repeatEnroll.stderr shouldBe """{"code":"page.conflict","installation_id":"${fx.installation}"}""" + "\n"

        // Settled unbound member -> hold 0, repeat same gen, enroll repeat while held still conflict
        val member = fx.seedSettledMember(UUID.randomUUID())
        val heldMember = fx.runCli(listOf("hold", "--workspace", member.workspaceId.toString()))
        heldMember.exitCode shouldBe 0
        val memberGen = WitnessCoordinates.document(heldMember.stdout.toByteArray())["hold_generation"] as String
        fx.runCli(listOf("hold", "--workspace", member.workspaceId.toString())).stdout shouldBe heldMember.stdout
        fx.verifyPeer(fx.peer1, member).holdGeneration.toString() shouldBe memberGen
        val enrollWhileHeld = fx.runCli(listOf("enroll", "--installation", fx.installation.toString()))
        enrollWhileHeld.exitCode shouldBe 1
        enrollWhileHeld.stderr shouldBe """{"code":"page.conflict","installation_id":"${fx.installation}"}""" + "\n"

        // Never-joined workspace -> hold 0, membership stays empty
        val neverJoined = UUID.randomUUID()
        MatrixMetadataDb.seedWorkspace(neverJoined)
        val heldNever = fx.runCli(listOf("hold", "--workspace", neverJoined.toString()))
        heldNever.exitCode shouldBe 0
        val neverPrefix = fx.verifyPeer(fx.peer1, ContinuityScope(fx.installation, neverJoined))
        neverPrefix.state shouldBe WorkspacePrefix.State.HELD
        neverPrefix.joined shouldBe false

        // Missing continuity -> 1 page.recovery_hold
        val missingCont = UUID.randomUUID()
        MatrixMetadataDb.seedWorkspace(missingCont)
        val missingScope = ContinuityScope(fx.installation, missingCont)
        fx.runtimeAuthority().join(fx.runtimeAuthority().observe(missingScope))
        assertRefusal(fx.runCli(listOf("hold", "--workspace", missingCont.toString())), "page.recovery_hold")

        // Unsettled reservation -> 1 page.recovery_hold
        val unsettled = fx.seedSettledMember(UUID.randomUUID())
        val auth = fx.runtimeAuthority()
        val pendingNext = ParticipantMarkers(MetadataMarker(unsettled, 2L, 2L, null), null)
        auth.reserve(auth.observe(unsettled), UUID.randomUUID(), pendingNext)
        assertRefusal(fx.runCli(listOf("hold", "--workspace", unsettled.workspaceId.toString())), "page.recovery_hold")

        // #1431 unfinished first use: clean record -> 0; dirty record -> 1 page.recovery_hold
        verifyFirstUseHoldCells(fx)

        // restore-witness with unchanged E0 and with unprovable history (corrupted peer copy)
        val headBefore = fx.readWitnessHead().head
        assertRefusal(fx.runCli(listOf("restore-witness", "--installation", fx.installation.toString())), "page.recovery_hold")
        val savedPeer1 = Files.readAllBytes(fx.peer1)
        Files.write(fx.peer1, savedPeer1 + byteArrayOf(32))
        assertRefusal(fx.runCli(listOf("restore-witness", "--installation", fx.installation.toString())), "page.recovery_hold")
        Files.write(fx.peer1, savedPeer1)
        fx.readWitnessHead().head shouldBe headBefore
    }

    private fun verifyFirstUseHoldCells(fx: OperatorMatrixFixture) {
        val cleanWs = UUID.randomUUID()
        val dirtyWs = UUID.randomUUID()
        MatrixMetadataDb.seedWorkspace(cleanWs)
        MatrixMetadataDb.seedWorkspace(dirtyWs)
        MatrixMetadataDb.runtimeConnection().use { db ->
            db.autoCommit = false
            val journal = WorkspaceJournal(db)
            journal.initializeFirstUse(ContinuityScope(fx.installation, cleanWs), 1L, UUID.randomUUID())
            journal.initializeFirstUse(ContinuityScope(fx.installation, dirtyWs), 1L, UUID.randomUUID())
            db
                .prepareStatement(
                    "INSERT INTO public.sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                        "VALUES (?, ?, 'dirty-site', false, 1, '{}'::jsonb, '{}'::jsonb)",
                ).use { ps ->
                    ps.setObject(1, UUID.randomUUID())
                    ps.setObject(2, dirtyWs)
                    ps.executeUpdate()
                }
            db.commit()
        }
        val cleanHold = fx.runCli(listOf("hold", "--workspace", cleanWs.toString()))
        cleanHold.exitCode shouldBe 0
        assertRefusal(fx.runCli(listOf("hold", "--workspace", dirtyWs.toString())), "page.recovery_hold")
    }

    private fun verifyRetiredColumn(fx: OperatorMatrixFixture) {
        val retireArgv = listOf("retire", "--installation", fx.installation.toString())
        assertRefusal(fx.runCli(retireArgv), "page.recovery_hold")
        val receiptId = UUID.randomUUID()
        fx.writeIsolationEvidence(fx.currentPin(), receiptId = receiptId, revoked = true)
        val retired = fx.runCli(retireArgv)
        retired.exitCode shouldBe 0

        val retiredPin = fx.currentPin()
        fx.writeActiveAuthority(retiredPin, epoch = 1L)
        assertRefusal(fx.runCli(listOf("enroll", "--installation", fx.installation.toString())), "page.recovery_hold")
        MatrixMetadataDb.resetOperationalTables()
        assertRefusal(fx.runCli(listOf("enroll", "--installation", fx.installation.toString())), "page.recovery_hold")
        val ws = UUID.randomUUID()
        MatrixMetadataDb.seedWorkspace(ws)
        assertRefusal(fx.runCli(listOf("hold", "--workspace", ws.toString())), "page.recovery_hold")
        assertRefusal(fx.runCli(listOf("restore-witness", "--installation", fx.installation.toString())), "page.recovery_hold")
        fx.runCli(retireArgv).stdout shouldBe retired.stdout

        // Conflicting request (mismatched pin) -> 1 page.recovery_hold
        fx.writeActiveAuthority(RegistryPin(1L, "0".repeat(64)), epoch = 1L)
        assertRefusal(fx.runCli(retireArgv), "page.recovery_hold")
    }

    private fun enrollAndActivate(fx: OperatorMatrixFixture): RegistryPin {
        val result = fx.enrollWithSocket()
        result.exitCode shouldBe 0
        val pin = fx.currentPin()
        fx.writeActiveAuthority(pin, epoch = 1L)
        return pin
    }

    private fun decodeBarrier(entry: WitnessEntry): Map<String, Any?>? {
        if (entry.kind != WitnessKind.HOLD) return null
        val doc = WitnessCoordinates.document(entry.payload)
        return doc.takeIf { "rebuild" in it }
    }

    private fun assertRefusal(
        result: CliResult,
        code: String,
    ) {
        result.exitCode shouldBe 1
        result.stdout shouldBe ""
        result.stderr shouldBe """{"code":"$code"}""" + "\n"
    }
}
