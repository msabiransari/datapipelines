package co.datapipelines.application.pages

import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessLocation
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import kotlin.system.exitProcess

/** Invoked by the image's PropertiesLauncher only. No application context, Flyway, activation or scheduler. */
object EnrollmentRequirementsMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val response =
            runCatching {
                if (args.contentEquals(arrayOf("--inventory"))) {
                    inventory()
                } else {
                    require(args.isEmpty())
                    derive(System.getenv(), System.`in`, Path.of("/run/secrets/dp-pages/metadata-reader"))
                }
            }.getOrElse { cause ->
                if (cause is Error) throw cause
                exitProcess(1)
            }
        System.out.write(response)
        System.out.flush()
        if (System.out.checkError()) exitProcess(1)
    }

    internal fun derive(
        environment: Map<String, String>,
        input: InputStream,
        credentials: Path,
    ): ByteArray {
        val installation = UUID.fromString(environment.getValue("DP_PAGES_INSTALLATION_ID"))
        require(installation.toString() == environment["DP_PAGES_INSTALLATION_ID"])
        val fleet = PagesCapabilities.decode(inventory())
        return EnrollmentExchange.derive(input, installation) {
            val login = environment.getValue("DP_PAGES_ENROLLMENT_READER_USER")
            val target = WitnessCoordinates.document(environment.getValue("DP_PAGES_ENROLLMENT_COORDINATES").toByteArray())
            val metadata = Endpoint.decode(target)
            val connection = metadata.source(credentials, login)
            EnrollmentScanner.read(connection, login).also { it.requireCoveredBy(fleet) }
        }
    }

    /** Deployment may inspect the resolved image without a profile, credentials or any database contact. */
    internal fun inventory(): ByteArray {
        val resource = PagesCapabilities::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)
        val bytes = checkNotNull(resource).use { it.readNBytes(INVENTORY_LIMIT + 1) }
        require(bytes.size in 1..INVENTORY_LIMIT)
        PagesCapabilities.verifyBuild(bytes)
        return bytes
    }

    private const val INVENTORY_LIMIT = 1_048_576

    private class Endpoint(
        private val server: WitnessLocation.Postgres,
        private val reference: String,
    ) {
        fun source(
            mount: Path,
            expected: String,
        ): DriverManagerDataSource {
            require(mount.isAbsolute && mount.toRealPath() == mount)
            val file = mount.resolve(reference).toRealPath()
            require(file.startsWith(mount) && Files.isRegularFile(file, NOFOLLOW_LINKS))
            val bytes =
                Files.newInputStream(file, NOFOLLOW_LINKS).use {
                    it.readNBytes(MAX_SECRET_SIZE + 1).also { body -> require(body.size in 1..MAX_SECRET_SIZE) }
                }
            try {
                val secret = WitnessCoordinates.document(bytes)
                require(secret.keys == setOf("username", "password") && secret["username"] == expected)
                val password = requireNotNull(secret["password"] as? String).also { require(it.isNotEmpty()) }
                val url = java.net.URI("postgresql", null, server.host, server.port, "/${server.database}", null, null)
                val target = "jdbc:${url.toASCIIString()}?targetServerType=primary&connectTimeout=5&socketTimeout=20&readOnlyMode=always"
                return DriverManagerDataSource(target, expected, password)
            } finally {
                bytes.fill(0)
            }
        }

        companion object {
            private const val MAX_SECRET_SIZE = 65_536
            private val FIELDS = setOf("host", "port", "database", "schema", "reader_credential_ref")
            private val SECRET = Regex("[A-Za-z0-9_-]+")

            fun decode(fields: Map<String, Any?>): Endpoint {
                require(fields.keys == FIELDS && fields["schema"] == "public")
                val ref = requireNotNull(fields["reader_credential_ref"] as? String)
                require(SECRET.matches(ref))
                val tagged = fields.minus("reader_credential_ref").plus("kind" to "postgres")
                val target = WitnessCoordinates.location(tagged) as WitnessLocation.Postgres
                require('/' !in target.database && target.database !in setOf(".", ".."))
                return Endpoint(target, ref)
            }
        }
    }
}
