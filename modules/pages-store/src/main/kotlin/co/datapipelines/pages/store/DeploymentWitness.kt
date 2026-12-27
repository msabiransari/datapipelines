package co.datapipelines.pages.store

import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.PostgresWitness
import co.datapipelines.pages.witness.PrimaryWitnessPin
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessEntry
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessLocation
import org.postgresql.ds.PGSimpleDataSource
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import kotlin.system.exitProcess

/** Keep physical pins independent of the operator profile and of the journal being inspected. */
internal class DeploymentWitness(
    val identity: WitnessIdentity,
    val seed: EnrollmentSeed,
    val read: () -> WitnessEntry?,
) {
    companion object {
        fun connect(
            profile: StoreProfile,
            pins: Map<String, Any?>,
            mounts: MountedCredentials,
        ): DeploymentWitness {
            val identity = WitnessIdentity(pins.id("installation_id"), pins.id("witness_id"))
            require(profile.installation == identity.installation)
            val coordinates = WitnessCoordinates.location(requireNotNull(pins["witness_target"] as? Map<*, *>))
            require(profile.witness.location == coordinates)
            return when (coordinates) {
                is WitnessLocation.Directory -> {
                    require(pins.keys == COMMON)
                    DirectoryWitness(coordinates.path, identity).let { DeploymentWitness(identity, EnrollmentSeed(it), it::enrollmentHead) }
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
                        PostgresWitness(
                            source(coordinates, name, password),
                            pin,
                        ).let { DeploymentWitness(identity, EnrollmentSeed(it), it::enrollmentHead) }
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

        private fun Map<String, Any?>.id(key: String): UUID =
            UUID.fromString(requireNotNull(this[key] as? String)).also { require(it.toString() == this[key]) }

        private const val TIMEOUT_SECONDS = 5
        private val COMMON = setOf("installation_id", "witness_id", "witness_target")
        private val DATABASE = COMMON + setOf("system_identifier", "participant_primaries", "role")
    }
}
