package co.datapipelines.pages.store

import org.postgresql.ds.PGSimpleDataSource
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.system.exitProcess

/** Host-only provisioning process. A database administrator is never mounted into the derivation reader. */
object EnrollmentReaderAdmin {
    @JvmStatic
    fun main(args: Array<String>) {
        try {
            require(args.isEmpty())
            val environment = System.getenv()
            verifyCustody(environment)
            run(environment, MountedCredentials())
        } catch (_: Exception) {
            System.err.println("""{"code":"page.unavailable"}""")
            exitProcess(1)
        }
    }

    private fun verifyCustody(environment: Map<String, String>) {
        require(environment["DP_PAGES_CUSTODY_INHERITED"] == "9")
        val lock = Path.of(environment.getValue("DP_PAGES_CUSTODY_LOCK_FILE"))
        require(lock.isAbsolute && lock.toRealPath() == lock && Files.isRegularFile(lock, NOFOLLOW_LINKS))
        check(Files.isSameFile(lock, Path.of("/proc/self/fd/9")))
        check(Files.readAllLines(Path.of("/proc/self/fdinfo/9")).any { it.startsWith("lock:") && EXCLUSIVE.containsMatchIn(it) })
    }

    private val EXCLUSIVE = Regex(" FLOCK +ADVISORY +WRITE ")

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
