package co.datapipelines.application.admission

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.util.UUID

/** The registry a settled write enlists through offers the one verified connection, once, and nothing else. */
class VerifiedWriterLeaseTest {
    @Test
    fun `only the verified registration resolves, and only while it is current`() {
        withLease { writer, lease ->
            var current = true
            val registry = SingleLeaseWriterRegistry(lease) { current }
            registry.getVisible("reg", AdmissionSamples.workspaceId) shouldBeSameInstanceAs writer.datasource
            registry.getVisible("other", AdmissionSamples.workspaceId) shouldBe null
            registry.getVisible("reg", UUID.randomUUID()) shouldBe null
            current = false
            registry.getVisible("reg", AdmissionSamples.workspaceId) shouldBe null
        }
    }

    @Test
    fun `the verified connection is handed over once and a discard reaches its own pool`() {
        withLease { writer, lease ->
            val registry = SingleLeaseWriterRegistry(lease) { true }
            shouldThrow<IllegalStateException> { registry.poolFor(writer.datasource.copy(username = "someone_else")) }
            val pool = registry.poolFor(writer.datasource)
            pool.leaseConnection() shouldBeSameInstanceAs writer.connection
            shouldThrow<IllegalStateException> { pool.leaseConnection() }
            pool.close()
            lease.releaseUnused()
            verify(exactly = 0) { writer.connection.close() }
            pool.discard(writer.connection)
            verify(exactly = 1) { writer.pool.discard(writer.connection) }
        }
    }

    @Test
    fun `every other registry operation is refused`() {
        withLease { writer, lease ->
            val registry = SingleLeaseWriterRegistry(lease) { true }
            val operations =
                listOf<() -> Any?>(
                    { registry.list(null) },
                    { registry.get("reg") },
                    { registry.getLive("reg") },
                    { registry.isReadonlyLive("reg") },
                    { registry.exists("reg") },
                    { registry.save(writer.datasource, UUID.randomUUID()) },
                    { registry.validate(writer.datasource) },
                    { registry.delete("reg") },
                    { registry.testConnection("reg") },
                )
            for (operation in operations) shouldThrow<IllegalStateException> { operation() }
        }
    }

    private fun withLease(block: (ScriptedWriter, VerifiedWriterLease) -> Unit) {
        ScriptedWriter().use { writer ->
            writer.connection = mockk(relaxed = true)
            val pin =
                VerifiedWriterPin(WriterRegistrationPin.capture(AdmissionSamples.workspaceId, writer.datasource), writer.identity)
            val binding = requireNotNull(writer.binding)
            block(writer, VerifiedWriterLease(binding, writer.datasource, pin, writer.connection, writer.pool))
        }
    }
}
