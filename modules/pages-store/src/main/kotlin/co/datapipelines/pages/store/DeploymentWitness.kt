package co.datapipelines.pages.store

import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.PostgresWitness
import co.datapipelines.pages.witness.PrimaryWitnessPin
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessEntry
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessReconstruction
import co.datapipelines.pages.witness.WorkspaceAuthority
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
    val workspaces: WorkspaceAuthority,
    val reconstruction: WitnessReconstruction,
    val read: () -> WitnessEntry?,
    private val replay: ((WitnessEntry) -> Unit) -> WitnessHead,
) {
    /** A readable latest entry alone does not prove that the deployment has continuous enrollment history. */
    fun verifiedEnrollment(
        authority: EnrollmentAuthority,
        recovering: Boolean = false,
    ): WitnessHead {
        var enrolled = false
        val latest =
            replay { entry ->
                if (entry.kind == WitnessKind.ENROLL) {
                    check(!enrolled && entry.head.sequence == 0L)
                    val facts = WitnessCoordinates.document(entry.payload)
                    check(
                        facts["installation_id"] == identity.installation.toString() && facts["witness_id"] == identity.witness.toString(),
                    )
                    check(facts["epoch"] == entry.head.fence && facts["admission_generation"] == authority.admission)
                    val generation = checkNotNull(facts["after_generation"] as? Long)
                    val selected = checkNotNull(authority.registry)
                    check(generation in 1..selected.generation)
                    if (generation == selected.generation) check(facts["after_digest"] == selected.digest)
                    val seed = checkNotNull(facts["seed"] as? Map<*, *>)
                    check(seed["installation_id"] == facts["installation_id"] && seed["attempt_id"] == facts["attempt_id"])
                    check(facts["format"] == 1L && seed["format"] == facts["format"])
                    check(facts["predecessor_digest"] == null && seed["predecessor_digest"] == null)
                    enrolled = true
                }
            }
        check(enrolled && latest.identity == identity)
        check(latest.fence == authority.epoch || (recovering && latest.fence < authority.epoch))
        return latest
    }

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
                    DirectoryWitness(coordinates.path, identity).let {
                        connect(it, identity)
                    }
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
                        ).let { connect(it, identity) }
                    }
                }
            }
        }

        private fun connect(
            directory: DirectoryWitness,
            identity: WitnessIdentity,
        ) = DeploymentWitness(
            identity,
            EnrollmentSeed(directory),
            WorkspaceAuthority(directory),
            WitnessReconstruction(directory),
            directory::enrollmentHead,
            directory::replay,
        )

        private fun connect(
            database: PostgresWitness,
            identity: WitnessIdentity,
        ) = DeploymentWitness(
            identity,
            EnrollmentSeed(database),
            WorkspaceAuthority(database),
            WitnessReconstruction(database),
            database::enrollmentHead,
            database::replay,
        )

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
