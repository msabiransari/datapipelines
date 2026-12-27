package co.datapipelines.application.pages

import co.datapipelines.application.MetadataLogins
import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.ShippedMigrations
import co.datapipelines.application.TestRepoFiles
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessTarget
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * A1/A3 (original lines 295 and 337): two serving peers of one enrolled installation, each with its own read-only registry
 * mount and the production [EnrolledStartup]. A metadata or a witness restore behind an active peer is refused by that peer
 * and by every peer that starts; a mount that is stale, missing or partly copied after a publication is refused on its own
 * peer until the original publication is verified there.
 */
class EnrolledPeersPostgresTest {
    @TempDir
    lateinit var root: Path

    private val build = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
    private val fleet = PagesCapabilities.decode(build)
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val workspace = UUID.randomUUID()
    private val live = "scratch_enrolled_peers"
    private val restored = "scratch_enrolled_peers_restored"

    /** The one metadata coordinate every peer has; a restore replaces what is behind it. */
    private val metadata = DelegatingDataSource()
    private val jdbc = JdbcTemplate(metadata)
    private lateinit var location: WitnessLocation.Directory
    private lateinit var custodian: RegistryCustodian
    private lateinit var operator: Path
    private lateinit var published: RegistryPin

    @BeforeEach
    fun enroll() {
        val scratch = SharedPostgres.scratchDatabase(live.removePrefix("scratch_"))
        MetadataLogins.provision(scratch.jdbcUrl, scratch.username, scratch.password)
        val migrator = JdbcTemplate(DriverManagerDataSource(scratch.jdbcUrl, MetadataLogins.MIGRATOR, scratch.password))
        ShippedMigrations.paths().forEach { migrator.execute(MetadataLogins.migration(TestRepoFiles.read(it))) }
        serve(live)
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, 'peers', 'Before')", workspace) shouldBe 1

        location = WitnessLocation.Directory(Files.createDirectory(root.toRealPath().resolve("journal")))
        Files.createFile(location.path.resolve("writer.lock"))
        operator = Files.createDirectory(root.toRealPath().resolve("custody")).resolve("registry.json")
        custodian = RegistryCustodian(operator)
        val virgin = custodian.first(record(1, EnrollmentPhase.ENROLLING))
        published = custodian.update(virgin) { record(2) }
        DirectoryWitness(location.path, identity).provision(1L, seed(virgin, published))
    }

    @AfterEach
    fun drop() {
        listOf(restored, live).forEach { SharedPostgres.ownerJdbc.execute("""DROP DATABASE IF EXISTS "$it" WITH (FORCE)""") }
    }

    @Test
    fun `a metadata restore behind an active peer is refused by it and by a peer that starts`() {
        val active = Peer("a").also { it.start() }
        val second = Peer("b").also { it.start() }
        active.write("First")
        SharedPostgres.ownerJdbc.execute("""CREATE DATABASE "$restored" TEMPLATE "$live"""")
        active.write("Second")
        second.admitted()

        serve(restored)
        name() shouldBe "First"
        refusedEverywhere(active, second, Peer("c"))
        name() shouldBe "First"

        // The control: the same peers and the same history admit the metadata they were written with.
        serve(live)
        listOf(active, second, Peer("d")).forEach { it.start() }
        active.admitted()
        second.write("Third")
        committed() shouldBe 3L
    }

    @Test
    fun `a witness restore behind an active peer is refused by it and by a peer that starts`() {
        val active = Peer("a").also { it.start() }
        val second = Peer("b").also { it.start() }
        active.write("First")
        val stale = Files.readAllBytes(location.path.resolve("head"))
        active.write("Second")
        val current = Files.readAllBytes(location.path.resolve("head"))

        Files.write(location.path.resolve("head"), stale)
        refusedEverywhere(active, second, Peer("c"))
        name() shouldBe "Second"

        Files.write(location.path.resolve("head"), current)
        active.admitted()
        second.write("Third")
        committed() shouldBe 3L
    }

    @Test
    fun `a stale, missing or partial mount after a publication is refused on its peer until the original is verified on both`() {
        val first = Peer("a").also { it.start() }
        val second = Peer("b").also { it.start() }
        first.write("First")
        val before = published
        val old = Files.readAllBytes(operator)

        // Interrupted before the replacement: nothing was published, and both peers still verify the predecessor.
        shouldThrow<IllegalStateException> { custodian.update(before) { error("interrupted") } }
        Files.readAllBytes(operator).contentEquals(old) shouldBe true
        listOf(first, second).forEach { it.admitted() }

        val next = custodian.update(before) { record(3) }
        val bytes = Files.readAllBytes(operator)
        first.mount(bytes, next)
        // A running peer keeps the pin it started with: the replacement admits nothing on it before a verified restart.
        first.refused(PagesErrorCodes.PAGE_UNAVAILABLE)
        first.start()
        first.write("Second")

        val mounts: Map<String, () -> Unit> =
            mapOf(
                "stale file" to { second.mount(old, next) },
                "stale receipt" to { second.mount(bytes, before) },
                "missing file" to { second.mount(null, next) },
                "partial file" to { second.mount(bytes.copyOf(bytes.size / 2), next) },
            )
        for ((state, arrange) in mounts) {
            withClue(state) {
                arrange()
                second.refused(PagesErrorCodes.PAGE_UNAVAILABLE)
                shouldThrow<Exception> { second.start() }
                runCatching { RegistryReader.verified(second.registry, next) }.isSuccess shouldBe (state == "stale receipt")
            }
        }
        second.mount(bytes, next)
        listOf(first, second).forEach {
            RegistryReader.verified(it.registry, next).generation shouldBe 3L
            it.start()
        }
        second.write("Third")
        first.admitted()
        committed() shouldBe 3L
    }

    private fun refusedEverywhere(
        active: Peer,
        second: Peer,
        starting: Peer,
    ) {
        val head = DirectoryWitness(location.path, identity).read().head
        active.refused(PagesErrorCodes.PAGE_RECOVERY_HOLD)
        second.refused(PagesErrorCodes.PAGE_RECOVERY_HOLD)
        shouldThrow<IllegalStateException> { starting.start() }
        shouldThrow<IllegalStateException> { active.start() }
        DirectoryWitness(location.path, identity).read().head shouldBe head
    }

    /** One replica: its own mount and startup; the ordinary witness writer stands in for the host's socket service. */
    private inner class Peer(
        name: String,
    ) {
        val registry: Path = Files.createDirectory(root.toRealPath().resolve("peer-$name")).resolve("registry.json")
        private var startup = startup()

        init {
            mount(Files.readAllBytes(operator), published)
        }

        private fun startup() = EnrolledStartup(identity.installation, WitnessTarget(location, null), registry)

        fun mount(
            bytes: ByteArray?,
            pin: RegistryPin,
        ) {
            if (bytes == null) Files.delete(registry) else Files.write(registry, bytes)
            Files.write(registry.resolveSibling("registry.json.admission"), receipt(pin))
        }

        /** A process start: verified admission over the whole installation, then a new continuity. */
        fun start() {
            startup = startup()
            startup.verify(fleet, jdbc) {}
            startup.authority()
        }

        fun admitted() {
            browser().count(workspace)
        }

        fun refused(code: String) {
            shouldThrow<DatapipelinesException> { admitted() }.code shouldBe code
            shouldThrow<DatapipelinesException> { write("Refused") }.code shouldBe code
        }

        fun write(name: String) {
            writer().mutate(DesignAddress(workspace, DesignKind.SHAPE, UUID.randomUUID()), {}) {
                jdbc.update("UPDATE workspaces SET display_name = ? WHERE id = ?", name, workspace) shouldBe 1
            }
        }

        private fun continuity() = startup.continuity(fleet, jdbc)

        private fun browser() = DesignBrowser(jdbc, true, continuity())

        private fun writer(): DesignWriter {
            val rules = DesignCompatibility(fleet, continuity(), WorkspaceAuthority(DirectoryWitness(location.path, identity)))
            val transaction = TransactionTemplate(DataSourceTransactionManager(metadata))
            return DesignWriter(MetadataWriterGuard.NONE, transaction, jdbc, DesignFleetFence(jdbc, 4), rules)
        }
    }

    private fun serve(database: String) {
        val url = SharedPostgres.postgres.jdbcUrl.substringBeforeLast('/') + "/" + database
        metadata.setTargetDataSource(DriverManagerDataSource(url, MetadataLogins.RUNTIME, SharedPostgres.postgres.password))
    }

    private fun name(): String? = jdbc.queryForObject("SELECT display_name FROM workspaces WHERE id = ?", String::class.java, workspace)

    private fun committed(): Long {
        val prefix =
            WorkspaceAuthority(
                DirectoryWitness(location.path, identity),
            ).observe(ContinuityScope(identity.installation, workspace))
        prefix.state shouldBe WorkspacePrefix.State.READY
        return checkNotNull(prefix.markers).metadata.committedSequence
    }

    private fun record(
        generation: Long,
        phase: EnrollmentPhase = EnrollmentPhase.ACTIVE,
    ) = EnrollmentRecord(generation, identity.installation, phase, false, location, emptyMap(), emptyList())

    private fun receipt(pin: RegistryPin): ByteArray =
        WitnessCoordinates.encode(
            mapOf(
                "format" to 1L,
                "installation_id" to identity.installation.toString(),
                "witness_id" to identity.witness.toString(),
                "witness_target" to WitnessCoordinates.fields(location),
                "epoch" to 1L,
                "admission" to 1L,
                "generation" to pin.generation,
                "digest" to pin.digest,
            ),
        )

    /** The closed first-enrollment evidence the operator command journals before activation. */
    private fun seed(
        before: RegistryPin,
        after: RegistryPin,
    ): ByteArray {
        val shared =
            mapOf(
                "format" to 1L,
                "installation_id" to identity.installation.toString(),
                "attempt_id" to UUID.randomUUID().toString(),
                "predecessor_digest" to null,
            )
        val requirements =
            mapOf(
                "required_ids" to emptyList<String>(),
                "schema_floors" to emptyMap<String, Long>(),
                "writer_floors" to emptyMap<String, Long>(),
                "active_pins" to emptyList<String>(),
                "rollback_pins" to emptyList<String>(),
            )
        return WitnessCoordinates.encode(
            shared +
                mapOf(
                    "witness_id" to identity.witness.toString(),
                    "predecessor_sequence" to null,
                    "predecessor_fence" to null,
                    "epoch" to 1L,
                    "admission_generation" to 1L,
                    "before_generation" to before.generation,
                    "before_digest" to before.digest,
                    "after_generation" to after.generation,
                    "after_digest" to after.digest,
                    "seed" to shared + requirements,
                ),
        )
    }
}
