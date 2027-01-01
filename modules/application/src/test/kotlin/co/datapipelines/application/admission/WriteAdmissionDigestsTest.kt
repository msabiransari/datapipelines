package co.datapipelines.application.admission

import co.datapipelines.authorization.CanonicalValue
import co.datapipelines.authorization.FenceDimension
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.OauthGrantReference
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteScopeKind
import co.datapipelines.authorization.WriteSubjectKind
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class WriteAdmissionDigestsTest {
    private val digests = WriteAdmissionDigests(ByteArray(32) { (it + 10).toByte() })
    private val otherKeyDigests = WriteAdmissionDigests(ByteArray(32) { (it + 99).toByte() })
    private val now = Instant.parse("2026-12-15T00:00:00Z")

    @Test
    fun `rejects short keys and validates key pin continuity`() {
        shouldThrow<IllegalArgumentException> { WriteAdmissionDigests(ByteArray(31)) }
        digests.matchesKeyPin(digests.keyPin) shouldBe true
        digests.matchesKeyPin(otherKeyDigests.keyPin) shouldBe false
    }

    @Test
    fun `fence keys are domain-separated, deterministic, and collision-free across boundaries`() {
        val a = FenceTarget("business", FenceDimension.GRANT, listOf("ab", "c"))
        val b = FenceTarget("business", FenceDimension.GRANT, listOf("a", "bc"))
        val c = FenceTarget("system", FenceDimension.GRANT, listOf("ab", "c"))
        digests.fenceKey(a) shouldBe digests.fenceKey(a.copy())
        digests.fenceKey(a) shouldNotBe digests.fenceKey(b)
        digests.fenceKey(a) shouldNotBe digests.fenceKey(c)
    }

    @Test
    fun `the OAuth grant a write came from is no part of its identity`() {
        val base = command()
        val reference = OauthGrantReference(RegistrySide.SYSTEM, UUID.randomUUID())
        val underGrant = base.copy(authority = base.authority.copy(oauthGrant = reference))
        digests.commandId(underGrant) shouldBe digests.commandId(base)
        digests.commandDigest(digests.commandId(underGrant), underGrant) shouldBe digests.commandDigest(digests.commandId(base), base)
    }

    @Test
    fun `command_id isolates callers, actors, clients, subjects, operations, and retry keys`() {
        val base = command()
        val id = digests.commandId(base)
        id shouldBe digests.commandId(base.copy(deadline = now.plusSeconds(999)))

        val otherCaller = base.copy(authority = base.authority.copy(callerKind = WriteCallerKind.DELEGATED, callerId = "svc-backend-1"))
        val acting =
            base.copy(
                authority =
                    base.authority.copy(
                        callerId = "00000000-0000-4000-8000-000000000009",
                        acting = true,
                        actorId = "00000000-0000-4000-8000-000000000009",
                    ),
            )
        val otherRetry = base.copy(retryKey = "retry-other")
        val otherOp = base.copy(authority = base.authority.copy(operationId = "settings.other"))

        digests.commandId(otherCaller) shouldNotBe id
        digests.commandId(acting) shouldNotBe id
        digests.commandId(otherRetry) shouldNotBe id
        digests.commandId(otherOp) shouldNotBe id
    }

    @Test
    fun `command_digest canonicalizes objects, decimals, arrays, types, and absent vs null payloads`() {
        val objA =
            CanonicalValue.Obj.of(
                "z" to CanonicalValue.Decimal(BigDecimal("1.00")),
                "a" to CanonicalValue.Array(listOf(CanonicalValue.Integer(1), CanonicalValue.Bool(true), CanonicalValue.Null)),
                "b" to CanonicalValue.Bytes(byteArrayOf(0x0a, 0x0b)),
                "t" to CanonicalValue.Timestamp(now),
            )
        val objB =
            CanonicalValue.Obj.of(
                "t" to CanonicalValue.Timestamp(now),
                "b" to CanonicalValue.Bytes(byteArrayOf(0x0a, 0x0b)),
                "a" to CanonicalValue.Array(listOf(CanonicalValue.Integer(1), CanonicalValue.Bool(true), CanonicalValue.Null)),
                "z" to CanonicalValue.Decimal(BigDecimal("1")),
            )
        val cmdA = command(inputs = objA, payload = CanonicalValue.Obj.of("k" to CanonicalValue.Text("v")))
        val cmdB = command(inputs = objB, payload = CanonicalValue.Obj.of("k" to CanonicalValue.Text("v")), deadline = now.plusSeconds(60))

        val idA = digests.commandId(cmdA)
        digests.commandDigest(idA, cmdA) shouldBe digests.commandDigest(idA, cmdB)

        // Order matters in arrays; explicit types separate integer 1 from decimal 1; absent payload != Null != empty Obj.
        val reorderedArray =
            CanonicalValue.Obj.of(
                "z" to CanonicalValue.Decimal(BigDecimal("1")),
                "a" to CanonicalValue.Array(listOf(CanonicalValue.Bool(true), CanonicalValue.Integer(1), CanonicalValue.Null)),
                "b" to CanonicalValue.Bytes(byteArrayOf(0x0a, 0x0b)),
                "t" to CanonicalValue.Timestamp(now),
            )
        val intInsteadOfDec =
            CanonicalValue.Obj.of(
                "z" to CanonicalValue.Integer(1),
                "a" to CanonicalValue.Array(listOf(CanonicalValue.Integer(1), CanonicalValue.Bool(true), CanonicalValue.Null)),
                "b" to CanonicalValue.Bytes(byteArrayOf(0x0a, 0x0b)),
                "t" to CanonicalValue.Timestamp(now),
            )
        val baseDigest = digests.commandDigest(idA, cmdA)
        digests.commandDigest(idA, cmdA.copy(inputs = reorderedArray)) shouldNotBe baseDigest
        digests.commandDigest(idA, cmdA.copy(inputs = intInsteadOfDec)) shouldNotBe baseDigest
        digests.commandDigest(idA, cmdA.copy(payload = null)) shouldNotBe
            digests.commandDigest(idA, cmdA.copy(payload = CanonicalValue.Null))
        digests.commandDigest(idA, cmdA.copy(payload = null)) shouldNotBe
            digests.commandDigest(idA, cmdA.copy(payload = CanonicalValue.Obj.EMPTY))
        digests.commandDigest(idA, cmdA.copy(method = "POST")) shouldNotBe baseDigest
        digests.commandDigest(idA, cmdA.copy(concreteTarget = "/api/business/v1/other")) shouldNotBe baseDigest
    }

    private fun command(
        inputs: CanonicalValue.Obj = CanonicalValue.Obj.EMPTY,
        payload: CanonicalValue? = null,
        deadline: Instant = now.plusSeconds(30),
    ): WriteAdmissionCommand =
        WriteAdmissionCommand(
            authority =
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
                    datasourceId = "writer-pg@rev1",
                    operationId = "settings.change_own",
                    version = 1,
                    resourceId = "dp.business.api",
                    resourceVersion = 1,
                    policyId = "policy.settings.change_own",
                    policyVersion = 1,
                    roleId = "role.member",
                    action = "settings.change_own",
                    grantRevision = 1L,
                    sid = UUID.fromString("00000000-0000-4000-8000-000000000005"),
                    sessionRevision = 1L,
                    contextRevision = 1L,
                ),
            retryKey = "retry-1",
            method = "PUT",
            concreteTarget = "/api/business/v1/settings",
            inputs = inputs,
            payload = payload,
            deadline = deadline,
            fenceTargets = setOf(FenceTarget("business", FenceDimension.SESSION, listOf("sid-1"))),
        )
}
