package co.datapipelines.application.oauth

import co.datapipelines.auth.LoginBindingPin
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.ProviderPin
import co.datapipelines.authorization.SystemActionPin
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** The stored form of what a code or grant is pinned to: nothing is lost, and nothing unknown is read (#1239 §A.1). */
class SystemFlowPinsCodecTest {
    private val full =
        SystemFlowPins(
            entry = null,
            login = LoginEvidence(LoginMethod.OIDC, ProviderPin(UUID.randomUUID(), 3), LoginBindingPin(UUID.randomUUID(), 4)),
            admissionRevision = 5,
            actions =
                listOf(
                    SystemActionPin("a.read", UUID.randomUUID(), 1, Instant.parse("2026-12-26T10:00:00.123456Z"), "policy:1"),
                    SystemActionPin("b.write", UUID.randomUUID(), 2, null, "policy:2"),
                ),
            clientKeyRevision = 6,
            serviceRevision = 7,
        )

    @Test
    fun `pins read back exactly as written, whatever the order of their actions`() {
        val stored = SystemFlowPinsCodec.encode(full)
        SystemFlowPinsCodec.decode(stored) shouldBe full
        SystemFlowPinsCodec.encode(full.copy(actions = full.actions.reversed())) shouldBe stored
    }

    @Test
    fun `an unknown version or field is refused`() {
        val stored = SystemFlowPinsCodec.encode(full)
        shouldThrow<IllegalArgumentException> { SystemFlowPinsCodec.decode(stored.replace("\"v\":1", "\"v\":2")) }
        shouldThrow<IllegalArgumentException> { SystemFlowPinsCodec.decode(stored.replace("\"v\":1", "\"v\":1,\"extra\":true")) }
        shouldThrow<IllegalArgumentException> { SystemFlowPinsCodec.decode("[]") }
    }
}
