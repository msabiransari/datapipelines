package co.datapipelines.pages.store

import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.ServingAdmission
import co.datapipelines.pages.witness.ServingReceipt
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessLocation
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
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class StoreOperatorTest {
    @TempDir
    lateinit var root: Path
    private val shadow get() = root.resolve("peer")
    private val authority get() = root.resolve("operator/test_operator")
    private val history get() = root.resolve("history")
    private val registry get() = root.resolve("authority")
    private val witness = UUID.randomUUID()

    @Test
    fun `first enrollment checks the dedicated channel and retries independently of optional mounts`() {
        val profile = fixture()
        val fleet = Files.writeString(root.resolve("fleet"), """{"catalogIds":[],"schemas":{},"writers":{}}""")
        val socket = root.resolve("enroll.sock")
        val environment =
            mapOf(
                "DP_PAGES_ENROLLMENT_SOCKET" to socket.toString(),
                "DP_PAGES_FLEET_CAPABILITIES_FILE" to fleet.toString(),
                "DP_PAGES_FLEET_CAPABILITIES_SHA256" to hash(Files.readAllBytes(fleet)),
            )
        val credentials = MountedCredentials(root)
        val id = profile.installation
        val request = arrayOf("enroll", "--installation", id.toString())
        var scans = 0
        val control = StoreOperator(profile, credentials, environment) { scans++ }
        val action = StoreArguments.parse(request)
        val output = exchange(socket) { control.perform(action, request) }
        WitnessCoordinates.document(output.toByteArray())["installation_id"] shouldBe id.toString()
        val head = DirectoryWitness(history, WitnessIdentity(id, witness)).read().head
        head.sequence shouldBe 0L
        scans shouldBe 1
        val published = Files.readAllBytes(registry)
        published.contentEquals(Files.readAllBytes(shadow)) shouldBe true
        val pin = RegistryReader.pin(RegistryCodec.decode(published))
        proveReadOnlyStartup(profile, pin)
        val evidence = WitnessCoordinates.document(Files.readAllBytes(authority))
        Files.write(
            authority,
            WitnessCoordinates.encode(evidence + mapOf("history" to "enrolled", "generation" to 2L, "digest" to pin.digest)),
        )
        val retry = StoreOperator(profile, credentials, emptyMap()) { error("freshness probe on repeat") }
        val refusal = shouldThrow<StoreRefusal> { retry.perform(action, request) }
        refusal.envelope() shouldBe """{"code":"page.conflict","installation_id":"$id"}"""
        val admission = shadow.resolveSibling("peer.admission")
        val issued = Files.readAllBytes(admission)
        Files.write(admission, WitnessCoordinates.encode(WitnessCoordinates.document(issued) + ("admission" to 2L)))
        shouldThrow<StoreRefusal> { retry.perform(action, request) }.envelope() shouldBe """{"code":"page.recovery_hold"}"""
        Files.write(admission, issued)
        val activeProof = Files.readAllBytes(authority)
        val wrongEpoch = WitnessCoordinates.document(activeProof) + ("epoch" to 2L)
        Files.write(authority, WitnessCoordinates.encode(wrongEpoch))
        val changed = StoreOperator(profile, credentials, emptyMap()) { error("fallback") }
        shouldThrow<StoreRefusal> { changed.perform(action, request) }.envelope() shouldBe """{"code":"page.recovery_hold"}"""
        Files.write(authority, activeProof)
        Files.delete(shadow)
        val missing = StoreOperator(profile, credentials, emptyMap()) { error("peer bootstrap") }
        shouldThrow<StoreRefusal> { missing.perform(action, request) }.envelope() shouldBe """{"code":"page.recovery_hold"}"""
        Files.write(shadow, published)
        Files.delete(registry)
        shouldThrow<StoreRefusal> { retry.perform(action, request) }.envelope() shouldBe """{"code":"page.recovery_hold"}"""
        Files.notExists(registry) shouldBe true
        DirectoryWitness(history, WitnessIdentity(id, witness)).read().head shouldBe head
    }

    @Test
    fun `protected isolation readback controls retirement across interruption and duplicate CLI dispatch`() {
        val profile = fixture()
        val operator = MountedCredentials(root)
        val location = profile.witness.location
        val service = RegistryCustodian(registry)
        val pending = service.first(record(profile, 1L, EnrollmentPhase.ENROLLING))
        val before = service.update(pending) { record(profile, 2L, EnrollmentPhase.ACTIVE) }
        Files.copy(registry, shadow)
        val settings = WitnessCoordinates.document(Files.readAllBytes(authority))
        Files.write(
            authority,
            WitnessCoordinates.encode(settings + mapOf("history" to "enrolled", "generation" to 2L, "digest" to before.digest)),
        )
        val request = arrayOf("retire", "--installation", profile.installation.toString())
        val retire = StoreArguments.parse(request)

        fun apply() = StoreOperator(profile, operator, emptyMap()).perform(retire, request)
        Files.delete(history.resolve("writer.lock"))
        Files.delete(history)
        shouldThrow<StoreRefusal> { apply() }.envelope() shouldBe """{"code":"page.recovery_hold"}"""
        val progress = Files.readAllBytes(registry)
        val interrupted = RegistryCodec.decode(progress)
        val pin = RegistryReader.pin(interrupted)
        interrupted.generation shouldBe 3L
        interrupted.witness shouldBe location
        val evidence = authority.resolveSibling(profile.operator + "_retirement")
        val facts = retirement(profile, pin.digest)
        Files.write(evidence, WitnessCoordinates.encode(facts + ("writer_access_revoked" to false)))
        shouldThrow<StoreRefusal> { apply() }.envelope() shouldBe """{"code":"page.recovery_hold"}"""
        progress.contentEquals(Files.readAllBytes(registry)) shouldBe true
        Files.write(evidence, WitnessCoordinates.encode(facts))
        val first = apply()
        val after = Files.readAllBytes(registry)
        Files.delete(evidence)
        apply() shouldBe first
        val final = RegistryCodec.decode(after)
        final.history
            .single()
            .receipt
            .toString() shouldBe facts["receipt_id"]
        final.generation shouldBe 4L
        Files.readAllBytes(registry).contentEquals(after) shouldBe true
        Files.readAllBytes(shadow).contentEquals(after) shouldBe true
        Files.notExists(history) shouldBe true
    }

    private fun record(
        profile: StoreProfile,
        generation: Long,
        state: EnrollmentPhase,
    ) = EnrollmentRecord(
        generation,
        profile.installation,
        state,
        false,
        profile.witness.location,
        emptyMap(),
        emptyList(),
    )

    private fun retirement(
        profile: StoreProfile,
        digest: String,
    ) = mapOf(
        "format" to 1L,
        "installation_id" to profile.installation.toString(),
        "generation" to 3L,
        "digest" to digest,
        "operator" to profile.operator,
        "epoch" to 1L,
        "admission" to 1L,
        "blocked_ingress" to true,
        "quarantined" to true,
        "writer_access_revoked" to true,
        "isolated_peers" to listOf(shadow.toString()),
        "isolated_bindings" to emptyList<String>(),
        "receipt_id" to UUID.randomUUID().toString(),
        "verified_at" to "2026-11-18T00:00:00Z",
        "evidence_ref" to "immutable-fixture",
        "reason" to "history unavailable",
    )

    private fun verifyReceipt(
        profile: StoreProfile,
        pin: RegistryPin,
    ): ServingReceipt {
        val location = profile.witness.location
        val source = shadow.resolveSibling(shadow.fileName.toString() + ".admission")
        val document =
            mapOf(
                "format" to 1L,
                "installation_id" to profile.installation.toString(),
                "witness_id" to witness.toString(),
                "witness_target" to WitnessCoordinates.fields(location),
                "epoch" to 1L,
                "admission" to 1L,
                "generation" to pin.generation,
                "digest" to pin.digest,
            )
        WitnessCoordinates.document(Files.readAllBytes(source)) shouldBe document
        shouldThrow<IllegalArgumentException> { ServingReceipt.read(shadow, UUID.randomUUID(), location) }
        shouldThrow<IllegalArgumentException> { ServingReceipt.read(shadow, profile.installation, WitnessLocation.Directory(root)) }
        Files.write(source, WitnessCoordinates.encode(document + ("unexpected" to true)))
        shouldThrow<IllegalArgumentException> { ServingReceipt.read(shadow, profile.installation, location) }
        Files.write(source, WitnessCoordinates.encode(document))
        return ServingReceipt.read(shadow, profile.installation, location)
    }

    private fun proveReadOnlyStartup(
        profile: StoreProfile,
        expected: RegistryPin,
    ) {
        val identity = WitnessIdentity(profile.installation, witness)
        val coordinates = profile.witness.location as WitnessLocation.Directory
        val build =
            PagesCapabilities.verifyBuild(
                requireNotNull(javaClass.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() },
            )
        val proof = verifyReceipt(profile, expected)
        proof.identity shouldBe identity
        val service = ServingAdmission(shadow, proof.pin, proof.identity, coordinates, proof.epoch, proof.admission, proof.directory())
        var probes = 0
        val admitted = service.verify(build) { _, _ -> probes++ }
        service.members(admitted).isEmpty() shouldBe true
        val outdated = PagesCapabilities.decode("""{"catalogIds":[],"schemas":{},"writers":{}}""".toByteArray())
        shouldThrow<IllegalStateException> { service.verify(outdated) { _, _ -> probes++ } }
        probes shouldBe 1
        val copy = Files.readAllBytes(shadow)
        shouldThrow<IllegalStateException> { service.verify(build) { _, _ -> Files.write(shadow, copy + 32.toByte()) } }
        Files.write(shadow, copy)
        service.verify(build) { _, _ -> probes++ } shouldBe admitted
        probes shouldBe 2
    }

    private fun fixture(): StoreProfile {
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"))
        Files.createFile(Files.createDirectory(history).resolve("writer.lock"))
        val text = requireNotNull(javaClass.getResourceAsStream("/profiles/directory.json")).bufferedReader().use { it.readText() }
        val input = text.replace("/srv/witness", history.toString()).replace("/srv/fixture/enrollment.json", registry.toString())
        val profile = StoreProfile.decode(input.toByteArray())
        val fields =
            mapOf(
                "format" to 1L,
                "history" to "virgin",
                "generation" to null,
                "digest" to null,
                "epoch" to 1L,
                "admission" to 1L,
                "fenced" to true,
                "enrollment_file" to registry.toString(),
                "peers" to listOf(shadow.toString()),
                "witness_pin" to
                    mapOf(
                        "installation_id" to profile.installation.toString(),
                        "witness_id" to witness.toString(),
                        "witness_target" to WitnessCoordinates.fields(profile.witness.location),
                    ),
            )
        Files.createDirectory(authority.parent)
        Files.write(authority, WitnessCoordinates.encode(fields))
        return profile
    }

    private fun exchange(
        socket: Path,
        invoke: () -> String,
    ): String =
        ServerSocketChannel.open(UNIX).use { listener ->
            listener.bind(UnixDomainSocketAddress.of(socket))
            val service = Executors.newSingleThreadExecutor()
            try {
                val peer =
                    service.submit {
                        listener.accept().use { channel ->
                            val request = Channels.newInputStream(channel).readNBytes(1025)
                            Channels.newOutputStream(channel).write(answer(request))
                        }
                    }
                invoke().also { peer.get(5, TimeUnit.SECONDS) }
            } finally {
                service.shutdownNow()
            }
        }

    private fun hash(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun answer(request: ByteArray): ByteArray {
        val fields =
            WitnessCoordinates.document(request) +
                mapOf(
                    "required_ids" to emptyList<String>(),
                    "schema_floors" to emptyMap<String, Long>(),
                    "writer_floors" to emptyMap<String, Long>(),
                    "active_pins" to emptyList<String>(),
                    "rollback_pins" to emptyList<String>(),
                )
        val payload = WitnessCoordinates.encode(fields)
        return payload + "\n${hash(payload)}\n".toByteArray()
    }
}
