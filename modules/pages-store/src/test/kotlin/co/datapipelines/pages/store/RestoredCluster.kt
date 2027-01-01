package co.datapipelines.pages.store

import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.MountableFile
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/**
 * An isolated PostgreSQL 16 built from nothing but what a chain of signed manifests names: the base of the first one and
 * the archived WAL of the others. It recovers to the end of that WAL and then accepts writes.
 */
internal class RestoredCluster(
    chain: List<BackupManifestPayload>,
    archive: ArchiveStore,
    private val systemIdentifier: String,
    work: Path,
) : AutoCloseable {
    private val directory = Files.createDirectories(work.resolve("restore-$systemIdentifier"))
    private val container: GenericContainer<*>

    val host: String get() = container.host
    val port: Int get() = container.firstMappedPort

    init {
        val objects = chain.flatMap { link -> link.participants.filter { it.systemIdentifier == systemIdentifier }.flatMap { it.objects } }
        val base = objects.first { it.key.endsWith("/${CapturedBase.TAR}") }
        val wanted = listOf(base) + objects.distinct().filter { it.key.startsWith("wal/") }
        val deadline = OperationDeadline(READ_LIMIT)
        Files.createDirectories(directory.resolve("wal"))
        wanted.forEach { reference ->
            val name = reference.key.substringAfterLast('/')
            val target = if (name == CapturedBase.TAR) directory.resolve(name) else directory.resolve("wal").resolve(name)
            val stored = Files.newOutputStream(target).use { archive.readObject(reference.key, reference.versionId, deadline, it) }
            check(stored.sha256 == reference.sha256) { "The archive changed ${reference.key}" }
        }
        container =
            GenericContainer(ContainerTools.IMAGE)
                .withCopyFileToContainer(MountableFile.forHostPath(directory), "/archive")
                .withExposedPorts(PORT)
                .withCreateContainerCmdModifier { it.withEntrypoint("sh", "-c").withCmd(RESTORE) }
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 1))
                .withStartupTimeout(Duration.ofSeconds(START_SECONDS))
        container.start()
    }

    override fun close() {
        container.stop()
        directory.toFile().deleteRecursively()
    }

    private companion object {
        const val PORT = 5432
        const val START_SECONDS = 60L
        val READ_LIMIT: Duration = Duration.ofMinutes(2)
        const val RESTORE =
            "set -e; mkdir -m 700 /restore; tar -xf /archive/base.tar -C /restore; touch /restore/recovery.signal; " +
                "chown -R postgres:postgres /restore /archive; " +
                "exec su-exec postgres postgres -D /restore -c fsync=off -c \"restore_command=cp /archive/wal/%f %p\""
    }
}
