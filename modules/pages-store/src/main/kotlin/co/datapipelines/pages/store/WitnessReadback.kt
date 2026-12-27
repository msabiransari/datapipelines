package co.datapipelines.pages.store

import co.datapipelines.pages.witness.DirectoryReadback
import co.datapipelines.pages.witness.PostgresWitness
import co.datapipelines.pages.witness.PrimaryWitnessPin
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessLocation
import org.postgresql.ds.PGSimpleDataSource
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import kotlin.system.exitProcess

/** A separate protected classpath entry, never a maintenance subcommand or a readiness decision. */
object WitnessReadback {
    @JvmStatic
    fun main(args: Array<String>) {
        val status =
            report(
                System.getenv("DP_PAGES_STORE_PROFILE"),
                args.singleOrNull(),
                MountedCredentials(),
                System.out::println,
                System.err::println,
            )
        if (status != 0) exitProcess(status)
    }

    internal fun report(
        profile: String?,
        pin: String?,
        mounts: MountedCredentials,
        success: (String) -> Unit,
        failure: (String) -> Unit,
    ): Int {
        val status = invoke(profile, pin, mounts, success)
        if (status != 0) failure("""{"code":"page.unavailable"}""")
        return status
    }

    internal fun invoke(
        profilePath: String?,
        pinPath: String?,
        mounts: MountedCredentials,
        emit: (String) -> Unit,
    ): Int {
        val head =
            runCatching {
                val profile = StoreProfile.decode(protectedFile(profilePath))
                val pins = WitnessCoordinates.document(protectedFile(pinPath))
                inspect(profile, pins, mounts)
            }.getOrElse { cause ->
                if (cause is Error) throw cause
                return 1
            }
        emit(project(head))
        return 0
    }

    private fun inspect(
        profile: StoreProfile,
        pins: Map<String, Any?>,
        mounts: MountedCredentials,
    ): WitnessHead {
        val identity = WitnessIdentity(pins.id("installation_id"), pins.id("witness_id"))
        require(profile.installation == identity.installation)
        val coordinates = WitnessCoordinates.location(requireNotNull(pins["witness_target"] as? Map<*, *>))
        require(profile.witness.location == coordinates)
        return when (coordinates) {
            is WitnessLocation.Directory -> {
                require(pins.keys == COMMON)
                DirectoryReadback.inspect(coordinates, identity)
            }

            is WitnessLocation.Postgres -> {
                require(pins.keys == DATABASE)
                val reference = checkNotNull(profile.witness.credentialRef)
                val systems = requireNotNull(pins["participant_primaries"] as? List<*>).map { requireNotNull(it as? String) }
                val primary = requireNotNull(pins["system_identifier"] as? String)
                val user = requireNotNull(pins["role"] as? String)
                val pin = PrimaryWitnessPin(identity, coordinates, primary, user, custodian = true, systems.toSet())
                mounts.login(CredentialPurpose.WITNESS, reference) { name, password ->
                    check(name == user)
                    PostgresWitness(source(coordinates, name, password), pin).read().head
                }
            }
        }
    }

    private fun source(
        target: WitnessLocation.Postgres,
        login: String,
        secret: String,
    ) = PGSimpleDataSource().apply {
        serverNames = arrayOf(target.host)
        portNumbers = intArrayOf(target.port)
        databaseName = target.database
        user = login
        password = secret
        sslMode = "verify-full"
        targetServerType = "primary"
        connectTimeout = TIMEOUT_SECONDS
        socketTimeout = TIMEOUT_SECONDS
    }

    private fun protectedFile(input: String?): ByteArray {
        val file = Path.of(requireNotNull(input))
        require(file.isAbsolute && file.toRealPath() == file && Files.isRegularFile(file, NOFOLLOW_LINKS))
        return Files.newInputStream(file, NOFOLLOW_LINKS).use {
            it.readNBytes(LIMIT + 1).also { value -> require(value.size in 1..LIMIT) }
        }
    }

    private fun Map<String, Any?>.id(key: String): UUID =
        UUID.fromString(requireNotNull(this[key] as? String)).also { require(it.toString() == this[key]) }

    private fun project(head: WitnessHead): String =
        WitnessCoordinates
            .encode(
                mapOf(
                    "installation_id" to head.identity.installation.toString(),
                    "witness_id" to head.identity.witness.toString(),
                    "fence" to head.fence,
                    "sequence" to head.sequence,
                    "digest" to head.digest,
                ),
            ).decodeToString()

    private const val LIMIT = 1_048_576
    private const val TIMEOUT_SECONDS = 5
    private val COMMON = setOf("installation_id", "witness_id", "witness_target")
    private val DATABASE = COMMON + setOf("system_identifier", "participant_primaries", "role")
}
