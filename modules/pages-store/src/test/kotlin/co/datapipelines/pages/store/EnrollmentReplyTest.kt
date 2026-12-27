package co.datapipelines.pages.store

import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.witness.WitnessCoordinates
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.StandardProtocolFamily.UNIX
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class EnrollmentReplyTest {
    private val installation = UUID.randomUUID()
    private val attempt = UUID.randomUUID()
    private val exchange = EnrollmentExchange(installation, attempt, null)
    private val fleet =
        PagesCapabilities.decode(
            """{"catalogIds":["filter@1"],"schemas":{"page":[1,2]},"writers":{"page":[1,2]}}""".toByteArray(),
        )
    private val version =
        mapOf(
            "workspace_id" to UUID.randomUUID().toString(),
            "family" to "page",
            "name" to "orders",
            "version" to 1L,
            "body_hash" to "a".repeat(64),
            "schema_format" to 2L,
            "pins" to emptyList<String>(),
        )
    private val fields =
        WitnessCoordinates.document(exchange.request()) +
            mapOf(
                "required_ids" to listOf("filter@1"),
                "schema_floors" to mapOf("page" to 2L),
                "writer_floors" to mapOf("page" to 2L),
                "active_pins" to emptyList<String>(),
                "rollback_pins" to listOf(version),
            )

    @Test
    fun `even a correctly hashed reply must name this attempt and carry the retained format`() {
        val raw = WitnessCoordinates.encode(fields)
        exchange.verify(frame(raw).inputStream(), fleet).contentEquals(raw) shouldBe true
        listOf(
            "attempt_id" to UUID.randomUUID().toString(),
            "installation_id" to UUID.randomUUID().toString(),
            "predecessor_digest" to "0".repeat(64),
            "extra" to null,
            "schema_floors" to mapOf("page" to 1L),
            "writer_floors" to mapOf("page" to "2"),
            "active_pins" to listOf(version + ("format" to 1L)),
            "rollback_pins" to listOf(version, version),
            "required_ids" to listOf("filter@1", "filter@1"),
        ).forEach { change ->
            shouldThrow<IllegalArgumentException> {
                exchange.verify(
                    frame(WitnessCoordinates.encode(fields + change)).inputStream(),
                    fleet,
                )
            }
        }
        val incompatible = fields + ("required_ids" to listOf("filter@2"))
        val refusal = shouldThrow<StoreRefusal> { exchange.verify(frame(WitnessCoordinates.encode(incompatible)).inputStream(), fleet) }
        refusal.envelope() shouldBe """{"code":"page.incompatible"}"""
    }

    @Test
    fun `the byte digest covers the original line and the second line must end at EOF`() {
        val raw = WitnessCoordinates.encode(fields)
        val good = frame(raw)
        val duplicate = """{"format":1,"""".toByteArray() + raw.drop(1).toByteArray()
        val wrong = good.clone().also { it[it.lastIndex - 1] = 'X'.code.toByte() }
        listOf(good + 0.toByte(), good.copyOf(good.lastIndex), wrong, frame(duplicate), frame(raw + '\r'.code.toByte())).forEach {
            shouldThrow<IllegalArgumentException> { exchange.verify(it.inputStream(), fleet) }
        }
    }

    @Test
    fun `a stalled enrollment peer cannot retain the operator through the deadline`(
        @TempDir directory: Path,
    ) {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"))
        val path = directory.resolve("enroll.sock")
        val body = WitnessCoordinates.encode(fields)
        ServerSocketChannel.open(UNIX).use { listener ->
            listener.bind(UnixDomainSocketAddress.of(path))
            val client = EnrollmentChannel(path)
            val worker = Executors.newSingleThreadExecutor()
            try {
                val response =
                    worker.submit<ByteArray> {
                        listener.accept().use { peer ->
                            val request = Channels.newInputStream(peer).readNBytes(1025)
                            Channels.newOutputStream(peer).write(frame(body))
                            request
                        }
                    }
                client.derive(exchange, fleet, Duration.ofSeconds(5)).contentEquals(body) shouldBe true
                response.get(5, TimeUnit.SECONDS).contentEquals(exchange.request()) shouldBe true
                shouldThrow<java.io.IOException> { client.derive(exchange, fleet, Duration.ofMillis(100)) }
                listener.accept().use { peer ->
                    Channels.newInputStream(peer).readNBytes(1025).contentEquals(exchange.request()) shouldBe true
                }
            } finally {
                worker.shutdownNow()
            }
        }
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"))
        shouldThrow<IllegalArgumentException> { EnrollmentChannel(path) }
    }

    private fun frame(bytes: ByteArray): ByteArray {
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        return bytes + "\n$hash\n".toByteArray()
    }
}
