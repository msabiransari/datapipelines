package co.datapipelines.authorization

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class WriteAdmissionContractTest {
    private val now = Instant.parse("2026-12-15T00:00:00Z")
    private val sid = UUID.fromString("00000000-0000-4000-8000-000000000005")
    private val decisionId = UUID.fromString("00000000-0000-4000-8000-000000000400")
    private val receiptRef = UUID.fromString("00000000-0000-4000-8000-000000000500")
    private val transitionId = UUID.fromString("00000000-0000-4000-8000-000000000600")
    private val digestA = Digest32.of(ByteArray(32) { 0x01 })
    private val digestB = Digest32.of(ByteArray(32) { 0x80.toByte() })

    @Test
    fun `digest32 enforces 32 bytes, defensive copies, and unsigned ordering`() {
        val raw = ByteArray(32) { 0x01 }
        val digest = Digest32.of(raw)
        raw[0] = 0x7f
        assertEquals(1, digest.bytes()[0].toInt())
        assertTrue(digestA < digestB, "0x01 must sort before 0x80 under unsigned byte order")
        assertEquals(digestA, Digest32.fromHex(digestA.hex()))
        assertEquals(digestA.hashCode(), Digest32.fromHex(digestA.hex()).hashCode())
        assertTrue(digestA.toString().startsWith("Digest32("))
        assertThrows(IllegalArgumentException::class.java) { Digest32.of(ByteArray(31)) }
        assertThrows(IllegalArgumentException::class.java) { Digest32.fromHex("abcd") }
    }

    @Test
    fun `enums enforce F01 values and reject anonymous, scheduler, and scope none`() {
        for (state in WriteAdmissionState.entries) {
            assertEquals(state, WriteAdmissionState.fromWire(state.wire))
            assertEquals(state != WriteAdmissionState.ADMITTED, state.isTerminal)
        }
        assertThrows(IllegalArgumentException::class.java) { WriteAdmissionState.fromWire("unknown") }

        for (caller in WriteCallerKind.entries) {
            assertEquals(caller, WriteCallerKind.fromWire(caller.wire))
        }
        assertThrows(IllegalArgumentException::class.java) { WriteCallerKind.fromWire("anonymous") }
        assertThrows(IllegalArgumentException::class.java) { WriteCallerKind.fromWire("scheduler") }
        assertThrows(IllegalArgumentException::class.java) { WriteCallerKind.fromWire("unknown") }

        for (subject in WriteSubjectKind.entries) {
            assertEquals(subject, WriteSubjectKind.fromWire(subject.wire))
        }
        assertThrows(IllegalArgumentException::class.java) { WriteSubjectKind.fromWire("other") }

        for (channel in WriteChannel.entries) {
            assertEquals(channel, WriteChannel.fromWire(channel.wire))
        }
        assertThrows(IllegalArgumentException::class.java) { WriteChannel.fromWire("other") }

        for (scope in WriteScopeKind.entries) {
            assertEquals(scope, WriteScopeKind.fromWire(scope.wire))
        }
        assertThrows(IllegalArgumentException::class.java) { WriteScopeKind.fromWire("none") }
        assertThrows(IllegalArgumentException::class.java) { WriteScopeKind.fromWire("other") }
    }

    @Test
    fun `authority context enforces scope, session, acting, and caller invariants`() {
        val human = humanContext()
        assertEquals(WriteScopeKind.TENANT, human.scope)

        val actingHuman =
            human.copy(
                callerId = "00000000-0000-4000-8000-000000000009",
                acting = true,
                actorId = "00000000-0000-4000-8000-000000000009",
            )
        assertTrue(actingHuman.acting)

        val delegatedActing =
            actingHuman.copy(
                callerKind = WriteCallerKind.DELEGATED,
                callerId = "00000000-0000-4000-8000-000000000014",
            )
        assertEquals(WriteCallerKind.DELEGATED, delegatedActing.callerKind)

        val service =
            human.copy(
                callerKind = WriteCallerKind.SERVICE,
                callerId = "00000000-0000-4000-8000-000000000016",
                subjectId = "00000000-0000-4000-8000-000000000016",
                subjectKind = WriteSubjectKind.SERVICE,
                scope = WriteScopeKind.BUSINESS,
                tenantId = null,
                sid = null,
                sessionRevision = null,
                contextRevision = null,
            )
        assertEquals(WriteSubjectKind.SERVICE, service.subjectKind)

        val workspaceService = service.copy(scope = WriteScopeKind.WORKSPACE, workspaceId = "ws-1")
        assertEquals("ws-1", workspaceService.workspaceId)

        assertThrows(IllegalArgumentException::class.java) { human.copy(tenantId = null) }
        assertThrows(IllegalArgumentException::class.java) { human.copy(workspaceId = "ws-1") }
        assertThrows(IllegalArgumentException::class.java) { service.copy(tenantId = "t-1") }
        assertThrows(IllegalArgumentException::class.java) { workspaceService.copy(workspaceId = null) }
        assertThrows(IllegalArgumentException::class.java) { human.copy(sid = null) }
        assertThrows(IllegalArgumentException::class.java) { human.copy(sessionRevision = 0) }
        assertThrows(IllegalArgumentException::class.java) { service.copy(sid = sid) }
        assertThrows(IllegalArgumentException::class.java) { service.copy(acting = true, actorId = "actor-1") }
        assertThrows(IllegalArgumentException::class.java) { human.copy(acting = true, actorId = human.subjectId) }
        assertThrows(IllegalArgumentException::class.java) { human.copy(acting = false, actorId = "actor-1") }
        assertThrows(IllegalArgumentException::class.java) {
            delegatedActing.copy(callerId = delegatedActing.subjectId)
        }
        assertThrows(IllegalArgumentException::class.java) {
            delegatedActing.copy(callerId = delegatedActing.actorId!!)
        }
        assertThrows(IllegalArgumentException::class.java) { human.copy(callerId = "") }
        assertThrows(IllegalArgumentException::class.java) { human.copy(audience = "") }
        assertThrows(IllegalArgumentException::class.java) { human.copy(action = "") }
        assertThrows(IllegalArgumentException::class.java) { human.copy(version = 0) }
    }

    @Test
    fun `canonical value and fence targets enforce invariants`() {
        assertEquals("1", CanonicalValue.Decimal(BigDecimal("1.00")).canonicalText())
        assertEquals("0", CanonicalValue.Decimal(BigDecimal("-0.00")).canonicalText())
        assertEquals("1.5", CanonicalValue.Decimal(BigDecimal("1.50")).canonicalText())
        val bytesA = CanonicalValue.Bytes(byteArrayOf(1, 2, 3))
        val bytesB = CanonicalValue.Bytes(byteArrayOf(1, 2, 3))
        assertEquals(bytesA, bytesB)
        assertEquals(bytesA.hashCode(), bytesB.hashCode())
        assertArrayEquals(byteArrayOf(1, 2, 3), bytesA.copyBytes())
        assertNotEquals(bytesA, CanonicalValue.Bytes(byteArrayOf(1, 2, 4)))

        val obj = CanonicalValue.Obj.of("b" to CanonicalValue.Integer(2), "a" to CanonicalValue.Bool(true))
        assertEquals(2, obj.entries.size)
        assertThrows(IllegalArgumentException::class.java) {
            CanonicalValue.Obj.of("a" to CanonicalValue.Null, "a" to CanonicalValue.Text("dup"))
        }

        val target = FenceTarget("business", FenceDimension.GRANT, listOf("grant-1"))
        assertEquals(FenceDimension.GRANT, target.dimension)
        assertThrows(IllegalArgumentException::class.java) { FenceTarget("", FenceDimension.GRANT, listOf("g")) }
        assertThrows(IllegalArgumentException::class.java) { FenceTarget("business", FenceDimension.GRANT, emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { FenceTarget("business", FenceDimension.GRANT, listOf(" ")) }

        val openFence = WriteFence(digestA, epoch = 1, closed = false, transitionId = null)
        assertFalse(openFence.closed)
        assertTrue(WriteFence(digestA, epoch = 2, closed = true, transitionId = transitionId).closed)
        assertThrows(IllegalArgumentException::class.java) { WriteFence(digestA, 0, false, null) }
        assertThrows(IllegalArgumentException::class.java) { WriteFence(digestA, 1, true, null) }
        assertThrows(IllegalArgumentException::class.java) { WriteFence(digestA, 1, false, transitionId) }
    }

    @Test
    fun `admission command, record, and settlement compatibility validate invariants`() {
        val target = FenceTarget("business", FenceDimension.GRANT, listOf("grant-1"))
        val cmd =
            WriteAdmissionCommand(
                authority = humanContext(),
                retryKey = "retry-1",
                method = "PUT",
                concreteTarget = "/api/business/v1/settings",
                inputs = CanonicalValue.Obj.of("k" to CanonicalValue.Timestamp(now)),
                payload = CanonicalValue.Array(listOf(CanonicalValue.Text("x"))),
                deadline = now.plusSeconds(30),
                fenceTargets = setOf(target),
            )
        assertEquals("PUT", cmd.method)
        assertThrows(IllegalArgumentException::class.java) { cmd.copy(retryKey = "") }
        assertThrows(IllegalArgumentException::class.java) { cmd.copy(method = "") }
        assertThrows(IllegalArgumentException::class.java) { cmd.copy(concreteTarget = "") }
        assertThrows(IllegalArgumentException::class.java) { cmd.copy(fenceTargets = emptySet()) }

        val admitted =
            WriteAdmissionRecord(
                decisionId = decisionId,
                commandId = digestA,
                commandDigest = digestB,
                admittedAt = now,
                deadlineAt = now.plusSeconds(30),
                state = WriteAdmissionState.ADMITTED,
                receiptRef = null,
                settledAt = null,
                authority = humanContext(),
                fenceEpochs = mapOf(digestA to 1L),
            )
        assertEquals(WriteAdmissionState.ADMITTED, admitted.state)
        assertEquals(
            WriteAdmissionState.COMMITTED,
            admitted.copy(state = WriteAdmissionState.COMMITTED, receiptRef = receiptRef, settledAt = now.plusSeconds(1)).state,
        )
        assertEquals(
            WriteAdmissionState.CANCELLED,
            admitted.copy(state = WriteAdmissionState.CANCELLED, receiptRef = null, settledAt = now.plusSeconds(1)).state,
        )
        assertThrows(IllegalArgumentException::class.java) { admitted.copy(deadlineAt = now) }
        assertThrows(IllegalArgumentException::class.java) { admitted.copy(receiptRef = receiptRef) }
        assertThrows(IllegalArgumentException::class.java) {
            admitted.copy(state = WriteAdmissionState.COMMITTED, receiptRef = null, settledAt = now.plusSeconds(1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            admitted.copy(state = WriteAdmissionState.CANCELLED, receiptRef = receiptRef, settledAt = now.plusSeconds(1))
        }

        assertTrue(WriterCompatibilityResult(WriterCompatibilityStatus.OK, 1).isCompatible)
        assertFalse(WriterCompatibilityResult(WriterCompatibilityStatus.OK, 2).isCompatible)
        assertFalse(WriterCompatibilityResult(WriterCompatibilityStatus.INCOMPATIBLE, 1, "drift").isCompatible)
        assertFalse(WriterCompatibilityResult(WriterCompatibilityStatus.UNAVAILABLE, null, "down").isCompatible)

        val stubAuthority =
            object : LiveWriteAuthority {
                override fun requireCurrent(
                    command: WriteAdmissionCommand,
                    lockedEpochs: Map<Digest32, Long>,
                ): LiveAuthorityVerdict = LiveAuthorityVerdict.Current(command.fenceTargets)

                override fun requireDisclosureAllowed(
                    authority: WriteAuthorityContext,
                    decisionId: UUID,
                ): LiveAuthorityVerdict = LiveAuthorityVerdict.Current(emptySet())
            }
        stubAuthority.invalidateOnClose(transitionId, mapOf(digestA to 2L))
    }

    @Test
    fun `sealed outcomes and verdicts carry expected codes and fields`() {
        val admittedRecord =
            WriteAdmissionRecord(
                decisionId = decisionId,
                commandId = digestA,
                commandDigest = digestB,
                admittedAt = now,
                deadlineAt = now.plusSeconds(30),
                state = WriteAdmissionState.ADMITTED,
                receiptRef = null,
                settledAt = null,
                authority = humanContext(),
                fenceEpochs = mapOf(digestA to 1L),
            )
        val outcomes =
            listOf(
                WriteAdmissionOutcome.Admitted(admittedRecord, replayed = false),
                WriteAdmissionOutcome.Conflict(reason = "digest"),
                WriteAdmissionOutcome.Denied(reason = "closed"),
                WriteAdmissionOutcome.Unavailable(reason = "timeout"),
                WriteAdmissionOutcome.InvalidInput(reason = "bad"),
            )
        assertEquals(5, outcomes.size)
        assertEquals("application.conflict", (outcomes[1] as WriteAdmissionOutcome.Conflict).code)
        assertEquals("application.not_allowed", (outcomes[2] as WriteAdmissionOutcome.Denied).code)
        assertEquals("application.unavailable", (outcomes[3] as WriteAdmissionOutcome.Unavailable).code)
        assertEquals("application.invalid_input", (outcomes[4] as WriteAdmissionOutcome.InvalidInput).code)

        val closeOutcomes =
            listOf(
                WriteCloseOutcome.Closed(transitionId, mapOf(digestA to 2L), setOf(decisionId)),
                WriteCloseOutcome.Conflict(reason = "stale"),
                WriteCloseOutcome.Denied(reason = "missing"),
                WriteCloseOutcome.Unavailable(reason = "timeout"),
            )
        assertEquals(4, closeOutcomes.size)

        val verdicts =
            listOf(
                LiveAuthorityVerdict.Current(setOf(FenceTarget("business", FenceDimension.SESSION, listOf("s-1")))),
                LiveAuthorityVerdict.Stale("rev"),
                LiveAuthorityVerdict.Denied("revoked"),
                LiveAuthorityVerdict.Unavailable("down"),
            )
        assertEquals(4, verdicts.size)
    }

    @Test
    fun `settlement and lookup outcomes and port defaults behave as specified`() {
        val settlementOutcomes =
            listOf(
                WriterSettlementOutcome.Committed(receiptRef),
                WriterSettlementOutcome.Refused(receiptRef),
                WriterSettlementOutcome.Cancelled,
                WriterSettlementOutcome.Quarantined("mismatch"),
                WriterSettlementOutcome.WriterUnavailable("offline"),
            )
        assertEquals(5, settlementOutcomes.size)

        val lookupOutcomes =
            listOf(
                WriterLookupOutcome.Found(WriterSettlementOutcome.Committed(receiptRef)),
                WriterLookupOutcome.NotFound,
                WriterLookupOutcome.Quarantined("mismatch"),
                WriterLookupOutcome.WriterUnavailable("offline"),
            )
        assertEquals(4, lookupOutcomes.size)

        val stubSettlement =
            object : WriterSettlement {
                override fun settle(
                    decisionId: UUID,
                    commandDigest: Digest32,
                    datasourceId: String,
                    deadline: Instant,
                ): WriterSettlementOutcome = WriterSettlementOutcome.Cancelled

                override fun lookup(
                    decisionId: UUID,
                    commandDigest: Digest32,
                    datasourceId: String,
                    deadline: Instant,
                ): WriterLookupOutcome = WriterLookupOutcome.NotFound
            }
        assertEquals(WriterSettlementOutcome.Cancelled, stubSettlement.settle(decisionId, digestA, "ds-1"))
        assertEquals(WriterLookupOutcome.NotFound, stubSettlement.lookup(decisionId, digestA, "ds-1"))
    }

    private fun humanContext(): WriteAuthorityContext =
        WriteAuthorityContext(
            callerKind = WriteCallerKind.HUMAN,
            callerId = "00000000-0000-4000-8000-000000000002",
            clientId = "00000000-0000-4000-8000-000000000001",
            subjectId = "00000000-0000-4000-8000-000000000002",
            subjectKind = WriteSubjectKind.HUMAN,
            acting = false,
            actorId = null,
            channel = WriteChannel.SCREEN,
            audience = "https://auth.example.test/resources/business",
            scope = WriteScopeKind.TENANT,
            tenantId = "00000000-0000-4000-8000-000000000004",
            workspaceId = null,
            resourceWorkspaceId = "ws-1",
            datasourceId = "ds-writer@rev-1",
            operationId = "settings.change_own",
            version = 1,
            resourceId = "dp.business.api",
            resourceVersion = 1,
            policyId = "policy.settings.change_own",
            policyVersion = 1,
            roleId = "role.member",
            action = "settings.change_own",
            grantRevision = 3L,
            sid = sid,
            sessionRevision = 1L,
            contextRevision = 2L,
        )
}
