package co.datapipelines.pages.store

import org.postgresql.ds.PGSimpleDataSource
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import kotlin.system.exitProcess

/** Host-only provisioning process. A database administrator is never mounted into the derivation reader. */
object EnrollmentReaderAdmin {
    @JvmStatic
    fun main(args: Array<String>) {
        try {
            require(args.isEmpty())
            val environment = System.getenv()
            val lock = custodyLock(environment)
            require(lock.isAbsolute && lock.parent.toRealPath() == lock.parent)
            val privateDirectory = PosixFilePermissions.fromString("rwx------")
            require(Files.getPosixFilePermissions(lock.parent) == privateDirectory)
            require(Files.getOwner(lock.parent).name == System.getProperty("user.name"))
            val mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            FileChannel.open(lock, setOf(CREATE, WRITE, NOFOLLOW_LINKS), mode).use { channel ->
                require(Files.isRegularFile(lock, NOFOLLOW_LINKS) && Files.getOwner(lock) == Files.getOwner(lock.parent))
                require(Files.getPosixFilePermissions(lock) == mode.value())
                checkNotNull(channel.tryLock()).use { run(environment, MountedCredentials()) }
            }
        } catch (_: Exception) {
            System.err.println("""{"code":"page.unavailable"}""")
            exitProcess(1)
        }
    }

    private fun custodyLock(environment: Map<String, String>): Path {
        environment["DP_PAGES_CUSTODY_LOCK_FILE"]?.let { return Path.of(it) }
        val project = environment["APP_COMPOSE_PROJECT"].orEmpty().ifEmpty { "dp" }
        require(project.matches(Regex("[a-z0-9][a-z0-9_-]*")))
        val root = Path.of(System.getProperty("user.home"), ".local/state/datapipelines/pages/compose", project)
        Files.createDirectories(root, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        return root.resolve("enrollment.lock")
    }

    internal fun run(
        environment: Map<String, String>,
        credentials: MountedCredentials,
    ) {
        val path = Path.of(environment.getValue("DP_PAGES_STORE_PROFILE"))
        require(path.isAbsolute && path.toRealPath() == path && Files.isRegularFile(path, NOFOLLOW_LINKS))
        val profile = Files.newInputStream(path, NOFOLLOW_LINKS).use { StoreProfile.decode(it.readNBytes(PROFILE_LIMIT + 1)) }
        val target = profile.metadata.database
        val user = environment.getValue("DP_PAGES_ENROLLMENT_READER_USER")
        require(user !in PROTECTED.map(environment::getValue))
        require(target.host == environment.getValue("PGHOST") && target.database == environment.getValue("PGDATABASE"))
        require(target.port == (environment["PGPORT"] ?: "5432").toInt())
        val source =
            PGSimpleDataSource().apply {
                serverNames = arrayOf(target.host)
                portNumbers = intArrayOf(target.port)
                databaseName = target.database
                sslMode = "verify-full"
                targetServerType = "primary"
                connectTimeout = TIMEOUT_SECONDS
                socketTimeout = TIMEOUT_SECONDS
            }
        credentials.login(CredentialPurpose.ENROLLMENT_READER, checkNotNull(profile.metadata.reader)) { mounted, password ->
            require(mounted == user)
            source.getConnection(environment.getValue("PGUSER"), environment.getValue("PGPASSWORD")).use { admin ->
                ReaderProvisioner(admin, target, user).install(profile.enrollment, password)
            }
        }
    }

    private const val TIMEOUT_SECONDS = 10
    private const val PROFILE_LIMIT = 1_048_576
    private val PROTECTED = listOf("PGUSER", "SPRING_DATASOURCE_USERNAME", "SPRING_FLYWAY_USER")
}
