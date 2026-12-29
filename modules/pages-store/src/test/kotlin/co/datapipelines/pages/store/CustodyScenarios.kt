package co.datapipelines.pages.store

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue

/** The path of WAL from a primary to the archive: the slot holds it, the spool carries it, and only a readback lets it go. */
internal class CustodyScenarios(
    private val recovery: RecoveryRig,
) {
    private val source = recovery.rig.metadataSource
    private val custodian = recovery.custodian
    private val spool = custodian.spool.resolve(source)

    fun continuousCustody() {
        recovery.enroll()
        val first = checkNotNull(slot())
        first.active shouldBe true
        val taken = completeSegment()
        custodian.await("archived segment and a slot past it") {
            taken in archived() && checkNotNull(slot()).let { it.active && it.restart > first.restart }
        }
        completed() shouldNotContain taken
        custodian.alive shouldBe true

        val kept = refusedReadback()
        retriedOnce(kept)
        verifyObserver()
        custodian.start()
        custodian.awaitActive()
    }

    /** Other bytes already hold the archive key, so the readback cannot match what the spool file has. */
    private fun refusedReadback(): String {
        val next = nextSegment()
        recovery.archive.putImmutableObject(key(next), OTHER.inputStream(), OTHER.size.toLong(), deadline())
        completeSegment() shouldBe next
        custodian.await("refused custodian") { !custodian.alive }
        custodian.log.trim() shouldBe """{"code":"page.conflict"}"""
        completed() shouldContain next
        bytes(next) shouldBe OTHER
        return next
    }

    /** The next start uploads the kept file once, reads it back, and only then removes it. A further cycle has nothing to do. */
    private fun retriedOnce(kept: String) {
        val expected = Files.readAllBytes(spool.resolve(kept))
        expected shouldNotBe OTHER
        recovery.forget(key(kept))
        custodian.await("released slot") { checkNotNull(slot()).active.not() }
        val counting = CountingArchive(recovery.archive)
        recovery.receiver().use { it.prepare(counting, deadline()) }
        counting.uploads.count { it == key(kept) } shouldBe 1
        completed().shouldBeEmpty()
        bytes(kept).contentEquals(expected) shouldBe true
        counting.uploads.clear()
        recovery.receiver().use { it.prepare(counting, deadline()) }
        counting.uploads.shouldBeEmpty()
    }

    private fun verifyObserver() {
        val coordinator = recovery.rig.permits
        var seen = 0
        val barrier = {
            val state = coordinator.read(source)
            val drain = coordinator.acquireDrainProbe(source, java.util.UUID.randomUUID(), "independent")
            try {
                val tags =
                    MatrixMetadataDb
                        .adminConnection()
                        .use { db ->
                            db.single(
                                "SELECT string_agg(application_name, ',') FROM pg_stat_activity WHERE application_name LIKE 'dp-pages-%'",
                            )
                        }.split(',')
                val charged = state.activeGrants.sumOf { it.cliConnections + it.receiverConnections }
                tags.size shouldBe charged
                tags.any { it.startsWith("dp-pages-wal-") } shouldBe true
                val observer = state.activeGrants.single { it.incarnationId.startsWith(CommandBroker.OBSERVER) }
                tags.contains("dp-pages-cli-${observer.operationId}") shouldBe true
                drain.drainProbeConnections shouldBe 1
                seen++
            } finally {
                coordinator.release(source, drain.grantId)
            }
            Unit
        }
        recovery.receiver(barrier = barrier).use { receiver ->
            receiver.prepare(recovery.archive, deadline())
            receiver.start()
            custodian.await("receiver attached") { slot()?.active == true }
            receiver.cycle(recovery.archive, deadline())
            seen shouldBe 1
            val busy = List(2) { coordinator.acquireCli(source, java.util.UUID.randomUUID(), "operator-$it") }
            try {
                receiver.cycle(recovery.archive, deadline())
                seen shouldBe 1
            } finally {
                busy.forEach { coordinator.release(source, it.grantId) }
            }
        }
    }

    private fun slot() = MatrixMetadataDb.adminConnection().use(custodian::slot)

    private fun nextSegment(): String =
        MatrixMetadataDb.adminConnection().use { db ->
            db.single("SELECT pg_logical_emit_message(true, 'custody', 'filler')")
            db.single("SELECT pg_walfile_name(pg_current_wal_insert_lsn())")
        }

    private fun completeSegment(): String =
        nextSegment().also { MatrixMetadataDb.adminConnection().use { db -> db.single("SELECT pg_switch_wal()") } }

    private fun key(name: String) = WalNames.key(source, name)

    private fun archived(): List<String> =
        recovery.archive.listPrefix(WalNames.prefix(source), deadline()).map { it.substringAfterLast('/') }

    private fun bytes(name: String): ByteArray = recovery.archive.readObjectBytes(key(name), null, deadline())

    private fun completed(): List<String> =
        Files.list(spool).use { files ->
            files
                .map(Path::getFileName)
                .map(Path::toString)
                .filter(WalNames::completed)
                .toList()
        }

    private fun deadline() = OperationDeadline(Duration.ofSeconds(LIMIT_SECONDS))

    private class CountingArchive(
        private val archive: ArchiveStore,
    ) : ArchiveStore by archive {
        val uploads = ConcurrentLinkedQueue<String>()

        override fun putImmutableObject(
            objectId: String,
            stream: InputStream,
            contentLength: Long,
            deadline: OperationDeadline,
        ): StoredArchiveObject {
            uploads += objectId
            return archive.putImmutableObject(objectId, stream, contentLength, deadline)
        }
    }

    private companion object {
        const val LIMIT_SECONDS = 30L
        val OTHER = "not this segment".toByteArray()
    }
}
