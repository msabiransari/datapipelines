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
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessTarget
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/**
 * One enrolled installation on a scratch database with a real registry publication, and any number of serving peers, each with
 * its own read-only mount and the production [EnrolledStartup].
 */
internal class EnrolledPeerRig(
    private val root: Path,
) {
    val build = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
    val fleet = PagesCapabilities.decode(build)
    val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    val workspace = UUID.randomUUID()
    val live = "scratch_enrolled_peers"
    val restored = "scratch_enrolled_peers_restored"

    /** The one metadata coordinate every peer has; a restore replaces what is behind it. */
    val metadata = DelegatingDataSource()
    val jdbc = JdbcTemplate(metadata)
    private val plain = TransactionTemplate(DataSourceTransactionManager(metadata))

    /** The administrator of whatever is served now, for the damage no application role can do. */
    private val administration = DelegatingDataSource()
    val owner = JdbcTemplate(administration)

    /** The writers' transactions; a peer's sweep uses its own. */
    val transactions = HookedTransactions(plain)
    var now = 0L
    lateinit var location: WitnessLocation.Directory
    lateinit var custodian: RegistryCustodian
    lateinit var operator: Path
    lateinit var published: RegistryPin

    val authority get() = WorkspaceAuthority(DirectoryWitness(location.path, identity))

    fun enroll() {
        drop()
        copy(migrated, live)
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

    fun drop() {
        listOf(restored, live).forEach { SharedPostgres.ownerJdbc.execute("""DROP DATABASE IF EXISTS "$it" WITH (FORCE)""") }
    }

    /** One replica: its own mount and startup; the ordinary witness writer stands in for the host's socket service. */
    inner class Peer(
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
            epoch: Long = 1L,
        ) {
            if (bytes == null) Files.delete(registry) else Files.write(registry, bytes)
            Files.write(registry.resolveSibling("registry.json.admission"), receipt(pin, epoch))
        }

        /** The operator's publication at [epoch], as it is mounted after a witness reconstruction. */
        fun mount(epoch: Long) = mount(Files.readAllBytes(operator), published, epoch)

        /** A process start: verified admission over the whole installation, then a new continuity. */
        fun start() {
            startup = startup()
            startup.verify(fleet, jdbc) {}
            startup.authority()
        }

        fun admitted(id: UUID = workspace) {
            browser().count(id)
        }

        fun refused(
            code: String,
            id: UUID = workspace,
        ) {
            shouldThrow<DatapipelinesException> { admitted(id) }.code shouldBe code
            shouldThrow<DatapipelinesException> { write("Refused", id) }.code shouldBe code
        }

        fun write(
            name: String,
            id: UUID = workspace,
        ) {
            writer().mutate(DesignAddress(id, DesignKind.SHAPE, UUID.randomUUID()), {}) { rename(name, id) }
        }

        fun continuity() = startup.continuity(fleet, jdbc)

        /** This peer's own recovery sweep; it keeps its sightings between ticks. */
        fun sweep(): PagesRecoverySweep = PagesRecoverySweep(rules(), plain, jdbc, AGE, clock = { now })

        private fun browser() = DesignBrowser(jdbc, true, continuity())

        private fun writer() = DesignWriter(MetadataWriterGuard.NONE, transactions, jdbc, DesignFleetFence(jdbc, 4), rules())

        private fun rules() = DesignCompatibility(fleet, continuity(), authority)
    }

    fun workspace(name: String): UUID =
        UUID.randomUUID().also {
            jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Before')", it, name) shouldBe 1
        }

    fun rename(
        name: String,
        id: UUID = workspace,
    ) {
        jdbc.update("UPDATE workspaces SET display_name = ? WHERE id = ?", name, id) shouldBe 1
    }

    fun scope(id: UUID = workspace) = ContinuityScope(identity.installation, id)

    fun prefix(id: UUID = workspace): WorkspacePrefix = authority.observe(scope(id))

    fun head() = DirectoryWitness(location.path, identity).read().head

    fun rows(
        table: String,
        id: UUID = workspace,
    ): Int = checkNotNull(jdbc.queryForObject("SELECT count(*) FROM $table WHERE workspace_id = ?", Int::class.java, id))

    /** Every sighting of [sweep] is old enough on the next tick. */
    fun aged(
        sweep: PagesRecoverySweep,
        ticks: Int,
    ): List<PagesRecoveryReport> =
        (1..ticks).map {
            now += AGE.toNanos()
            sweep.tick()
        }

    /** The writer's process stops as soon as [landed] holds at a transaction boundary, or inside the effect. */
    fun killed(
        peer: Peer,
        id: UUID = workspace,
        landed: () -> Boolean,
    ) {
        val stop = { if (landed()) throw Killed() }
        transactions.before = stop
        transactions.after = stop
        try {
            shouldThrow<Killed> { peer.write("After", id) }
        } finally {
            transactions.before = {}
            transactions.after = {}
        }
        landed() shouldBe true
    }

    fun serve(database: String) {
        val server = SharedPostgres.postgres
        val url = server.jdbcUrl.substringBeforeLast('/') + "/" + database
        metadata.setTargetDataSource(DriverManagerDataSource(url, MetadataLogins.RUNTIME, server.password))
        administration.setTargetDataSource(DriverManagerDataSource(url, server.username, server.password))
    }

    /** A metadata backup of this moment; [serve] with [restored] restores it. */
    fun backup() {
        copy(live, restored)
    }

    /** A copy keeps every grant but not the database's owner, and the migration login owns the schema through it. */
    private fun copy(
        source: String,
        target: String,
    ) = SharedPostgres.ownerJdbc.execute("""CREATE DATABASE "$target" OWNER "${MetadataLogins.MIGRATOR}" TEMPLATE "$source"""")

    /** Runs [work] in a committed metadata transaction of its own, outside every writer. */
    fun <T : Any> journal(work: (WorkspaceJournal) -> T): T =
        checkNotNull(plain.execute { jdbc.execute(ConnectionCallback { db -> work(WorkspaceJournal(db)) }) })

    /** Every marker and receipt row as stored, and the witness head: equal evidence means that nothing was written. */
    fun evidence(): List<Any?> =
        listOf("site_continuity", "site_operations").map { table ->
            jdbc.queryForList("SELECT to_jsonb(t)::text FROM $table t ORDER BY 1", String::class.java)
        } + head()

    /** The first use is recorded and the witness knows nothing of it. */
    fun recorded(id: UUID = workspace): Boolean = rows("site_continuity", id) == 1 && !prefix(id).joined

    /** The operator retires the installation under the next fence. */
    fun retire() {
        val head = head()
        DirectoryWitness(location.path, identity).advance(head, head.fence + 1, WitnessKind.RETIRE, "retired".toByteArray())
    }

    fun name(id: UUID = workspace): String? =
        jdbc.queryForObject("SELECT display_name FROM workspaces WHERE id = ?", String::class.java, id)

    fun committed(): Long {
        val prefix =
            WorkspaceAuthority(
                DirectoryWitness(location.path, identity),
            ).observe(ContinuityScope(identity.installation, workspace))
        prefix.state shouldBe WorkspacePrefix.State.READY
        return checkNotNull(prefix.markers).metadata.committedSequence
    }

    fun record(
        generation: Long,
        phase: EnrollmentPhase = EnrollmentPhase.ACTIVE,
    ) = EnrollmentRecord(generation, identity.installation, phase, false, location, emptyMap(), emptyList())

    private fun receipt(
        pin: RegistryPin,
        epoch: Long,
    ): ByteArray =
        WitnessCoordinates.encode(
            mapOf(
                "format" to 1L,
                "installation_id" to identity.installation.toString(),
                "witness_id" to identity.witness.toString(),
                "witness_target" to WitnessCoordinates.fields(location),
                "epoch" to epoch,
                "admission" to 1L,
                "generation" to pin.generation,
                "digest" to pin.digest,
            ),
        )

    /** The closed first-enrollment evidence the operator command journals before activation. */
    fun seed(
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

    companion object {
        val AGE: Duration = Duration.ofSeconds(30)

        /** The shipped schema, migrated once by the migration login; every installation is a copy of it. */
        private val migrated: String by lazy {
            val name = "enrolled_peers_migrated"
            val scratch = SharedPostgres.scratchDatabase(name)
            MetadataLogins.provision(scratch.jdbcUrl, scratch.username, scratch.password)
            val migrator = JdbcTemplate(DriverManagerDataSource(scratch.jdbcUrl, MetadataLogins.MIGRATOR, scratch.password))
            ShippedMigrations.paths().forEach { migrator.execute(MetadataLogins.migration(TestRepoFiles.read(it))) }
            "scratch_$name"
        }
    }
}

/** The process stopped here: nothing after this point runs, not even a writer's own recovery. */
internal class Killed : Error("the writer's process stopped")
