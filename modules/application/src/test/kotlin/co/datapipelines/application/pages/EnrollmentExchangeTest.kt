package co.datapipelines.application.pages

import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.witness.WitnessCoordinates
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class EnrollmentExchangeTest {
    private val installation = UUID.randomUUID()
    private val attempt = UUID.randomUUID()
    private val virgin = """{"format":1,"installation_id":"$installation","attempt_id":"$attempt","predecessor_digest":null}"""
    private val snapshot = EnrollmentInventory(setOf("title@1", "grid@2"), mapOf("page" to 1..2), emptySet(), emptySet())

    @Test
    fun `inventory projection is the exact packaged serving resource`() {
        val resource = requireNotNull(javaClass.getResourceAsStream(PagesCapabilities.RESOURCE))
        resource.use { it.readBytes() }.contentEquals(EnrollmentRequirementsMain.inventory()) shouldBe true
    }

    @Test
    fun `the closed reply binds identity and hashes exactly one sorted UTF-8 line`() {
        val digest = "f".repeat(64)
        listOf(virgin, virgin.replace("null", "\"$digest\"")).forEach { evidence ->
            val frame = EnrollmentExchange.derive((evidence + "\n").byteInputStream(), installation) { snapshot }
            val lines = frame.decodeToString().split('\n')
            lines.size shouldBe 3
            lines.last() shouldBe ""
            val body = lines.first().toByteArray()
            val expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body))
            lines[1] shouldBe expected
            val identity = WitnessCoordinates.document(evidence.toByteArray())
            val reply = WitnessCoordinates.document(body)
            val result =
                mapOf(
                    "required_ids" to listOf("grid@2", "title@1"),
                    "schema_floors" to mapOf("page" to 2L),
                    "writer_floors" to mapOf("page" to 2L),
                    "active_pins" to emptyList<Any>(),
                    "rollback_pins" to emptyList<Any>(),
                )
            reply shouldBe identity + result
        }
    }

    @Test
    fun `no stale identity second request or ignored member may open a reader`() {
        val calls = AtomicInteger()
        val wire = "$virgin\n"
        val cases =
            listOf(
                virgin,
                wire + wire,
                wire + " ",
                wire.replace("\n", "\r\n"),
                wire.replace("1,", "1.0,"),
                wire.replace("1,", "1,\"format\":1,"),
                wire.replace("1,", "2,"),
                wire.replace("null", "false"),
                wire.replace("null", "\"ABC\""),
                wire.replace("null", "null,\"role\":\"owner\""),
                wire.replace(installation.toString(), UUID.randomUUID().toString()),
                wire.replace(attempt.toString(), "0-0-0-0-0"),
                wire.replace("predecessor_digest", "extra"),
                wire + "x".repeat(2048),
            )
        cases.forEach { text ->
            shouldThrow<IllegalArgumentException> {
                EnrollmentExchange.derive(text.byteInputStream(), installation) {
                    calls.incrementAndGet()
                    snapshot
                }
            }
        }
        calls.get() shouldBe 0
        shouldThrow<IllegalStateException> {
            EnrollmentExchange.derive(ByteArrayInputStream(wire.toByteArray()), installation) { error("incomplete history") }
        }
    }
}
