package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessCoordinates
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

class WitnessReadbackTest {
    @TempDir
    lateinit var root: Path

    private val profile = checkNotNull(javaClass.getResourceAsStream("/profiles/directory.json")).use { it.readBytes() }
    private val operator = StoreProfile.decode(profile)

    @Test
    fun `the protected entry selects only the pinned committed head and excludes participant evidence`() {
        val path = Files.createDirectory(root.resolve("history"))
        val installation = operator.installation
        val witness = UUID.randomUUID()
        val profileFile = Files.writeString(root.resolve("ops"), profile.decodeToString().replace("/srv/witness", path.toString()))
        val coordinates = mapOf("kind" to "directory", "path" to path.toString())
        val expected =
            mapOf(
                "installation_id" to installation.toString(),
                "witness_id" to witness.toString(),
                "witness_target" to coordinates,
            )
        val pins = Files.write(root.resolve("pins"), WitnessCoordinates.encode(expected))
        Files.createFile(path.resolve("writer.lock"))
        val record = committed(installation, witness)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(record))
        val output = mutableListOf<String>()
        val secrets = MountedCredentials(root)
        val inspect = { WitnessReadback.invoke(profileFile.toString(), pins.toString(), secrets, output::add) }
        inspect() shouldBe 1
        val selected = Files.write(path.resolve(digest), record)
        val selector = Files.writeString(path.resolve("head"), digest)
        val before = Files.getLastModifiedTime(selector)
        inspect() shouldBe 0
        val actual = WitnessCoordinates.document(output.single().toByteArray())
        actual shouldBe expected.minus("witness_target") + mapOf("sequence" to 0L, "fence" to 1L, "digest" to digest)
        Files.getLastModifiedTime(selector) shouldBe before
        output.clear()
        Files.write(pins, WitnessCoordinates.encode(expected + ("witness_id" to UUID.randomUUID().toString())))
        inspect() shouldBe 1
        Files.write(pins, WitnessCoordinates.encode(expected))
        Files.write(selected, record.copyOf(record.size - 1))
        inspect() shouldBe 1
        output.isEmpty() shouldBe true
    }

    @Test
    fun `the probe cannot authorize itself from an unpinned or untrusted document`() {
        val op = Files.write(root.resolve("profile"), profile)
        val pins = Files.writeString(root.resolve("pins"), "{}")
        val secret = MountedCredentials(root)
        WitnessReadback.invoke(op.toString(), pins.toString(), secret) { error("No admission") } shouldBe 1
        WitnessReadback.invoke(null, null, secret) { error("No profile") } shouldBe 1
        WitnessReadback.invoke("relative", null, secret) { error("Invalid path") } shouldBe 1
        Files.delete(op)
        WitnessReadback.invoke(op.toString(), null, secret) { error("No file") } shouldBe 1
    }

    @Test
    fun `operator transport refuses a plaintext peer before authentication with a single redacted diagnostic`() {
        val directory = Files.createDirectory(root.resolve("witness"))
        val login = """{"username":"probe_owner","password":"synthetic"}"""
        Files.writeString(directory.resolve("witness_admin"), login)
        val localhost = java.net.InetAddress.getByName("127.0.0.1")
        java.net.ServerSocket(0, 1, localhost).use { listener ->
            val profile = checkNotNull(javaClass.getResourceAsStream("/profiles/postgres.json")).use { it.readBytes() }
            val text =
                profile
                    .decodeToString()
                    .replace("peer.invalid", localhost.hostAddress)
                    .replaceFirst("5432", listener.localPort.toString())
            val op = Files.writeString(root.resolve("profile"), text)
            val decoded = StoreProfile.decode(text.toByteArray())
            val pins = databasePins(decoded)
            val peer =
                java.util.concurrent.CompletableFuture.supplyAsync {
                    listener.soTimeout = 5_000
                    listener.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val request = java.io.DataInputStream(socket.getInputStream())
                        request.readInt() shouldBe 8
                        request.readInt() shouldBe 80877103
                        socket.getOutputStream().write('N'.code)
                        request.read()
                    }
                }
            val err = mutableListOf<String>()
            val out = mutableListOf<String>()
            WitnessReadback.report(op.toString(), pins.toString(), MountedCredentials(root), out::add, err::add) shouldBe 1
            err shouldBe listOf("""{"code":"page.unavailable"}""")
            out.isEmpty() shouldBe true
            peer.get(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe -1
        }
    }

    private fun databasePins(profile: StoreProfile): Path {
        val fields =
            mapOf(
                "installation_id" to profile.installation.toString(),
                "witness_id" to UUID.randomUUID().toString(),
                "witness_target" to WitnessCoordinates.fields(profile.witness.location),
                "role" to "probe_owner",
                "system_identifier" to "34",
                "participant_primaries" to listOf("45", "56"),
            )
        return Files.write(root.resolve("pins"), WitnessCoordinates.encode(fields))
    }

    private fun committed(
        installation: UUID,
        witness: UUID,
    ): ByteArray {
        val data = ByteArrayOutputStream()
        DataOutputStream(data).use { db ->
            db.writeByte(1)
            listOf(installation, witness).forEach {
                db.writeLong(it.mostSignificantBits)
                db.writeLong(it.leastSignificantBits)
            }
            db.writeLong(0)
            db.writeLong(1)
            db.write(ByteArray(32))
            db.writeByte(1)
            db.writeInt(1)
            db.writeByte(1)
        }
        return data.toByteArray()
    }
}
