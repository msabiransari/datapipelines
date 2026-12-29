package co.datapipelines.application.pages

import co.datapipelines.pages.ContentMarkerProbe
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.CutoverPin
import co.datapipelines.pages.witness.DirectoryRuntime
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.LiveWorkspaceOperation
import co.datapipelines.pages.witness.PostgresCustodyExtension
import co.datapipelines.pages.witness.PostgresWitness
import co.datapipelines.pages.witness.RegisteredMigrationPin
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.ServingAdmission
import co.datapipelines.pages.witness.ServingReceipt
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessEntry
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessOperationView
import co.datapipelines.pages.witness.WitnessReconciliationPort
import co.datapipelines.pages.witness.WitnessReportRecord
import co.datapipelines.pages.witness.WitnessTarget
import co.datapipelines.pages.witness.WitnessUnavailableException
import co.datapipelines.pages.witness.WorkspaceAuthority
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Properties
import java.util.UUID

/** The serving role has no custody updater or automatic fallback to deployment credentials. */
class EnrolledStartup(
    private val installation: UUID,
    private val target: WitnessTarget,
    private val registry: Path,
    private val witnessMount: Path = Path.of("/run/secrets/dp-pages/witness"),
) {
    /**
     * Admits a starting peer over every state of the continuity table that a stopped writer can leave (#1431). The metadata
     * side is one repeatable snapshot, read between the two witness reads of [ServingAdmission.verify].
     */
    fun verify(
        fleet: PagesCapabilities,
        metadata: JdbcOperations,
        verifyInventory: () -> Unit,
    ): WitnessHead = verifyWithStores(fleet, metadata, contentProbe = null, verifyStores = {}, verifyInventory = verifyInventory)

    /**
     * Admits a starting peer over retained designs, active content-store physical probes, and continuity markers.
     */
    fun verifyWithStores(
        fleet: PagesCapabilities,
        metadata: JdbcOperations,
        contentProbe: ContentMarkerProbe?,
        verifyStores: () -> Unit,
        verifyInventory: () -> Unit,
    ): WitnessHead {
        val admission = checkedAdmission()
        val participants =
            ServingParticipants(
                { pending -> metadata.snapshot { db -> ServingParticipants.snapshot(db, installation, pending) } },
                { scope, participant -> contentProbe?.readMarker(scope, participant.bindingId) },
            )
        return admission.verify(fleet) { record, head ->
            verifyInventory()
            verifyStores()
            participants.verify(admission, record, head)
        }
    }

    /** Reads the admission-verified read-only registry copy (never opening the operator profile). */
    fun verifiedRegistry(): EnrollmentRecord {
        checkedAdmission()
        return RegistryReader.verified(registry, boot.pin)
    }

    private val boot by lazy { ServingReceipt.read(registry, installation, target.location) }

    fun continuity(
        fleet: PagesCapabilities,
        metadata: JdbcOperations,
        contentProbe: ContentMarkerProbe? = null,
    ): WorkspaceContinuity =
        WorkspaceContinuity(
            installation,
            { scope ->
                val admission = checkedAdmission()
                val tip = admission.verify(fleet) { _, _ -> }
                admission.prefix(scope, tip)
            },
            { scope ->
                checkNotNull(
                    metadata.execute(
                        ConnectionCallback { db -> ServingParticipants.captured(db, installation, scope.workspaceId) },
                    ),
                )
            },
            { scope, participant -> contentProbe?.readMarker(scope, participant.bindingId) },
        )

    /** Credential separation is physical on the host and role-enforced by the independent primary. */
    fun authority(): WorkspaceAuthority {
        checkedAdmission()
        return when (val location = target.location) {
            is WitnessLocation.Directory -> {
                WorkspaceAuthority(DirectoryRuntime(location, boot.identity))
            }

            is WitnessLocation.Postgres -> {
                val db = runtimeConnection(location, checkNotNull(target.credentialRef), checkNotNull(boot.role))
                WorkspaceAuthority(PostgresWitness(db, boot.databasePin()))
            }
        }
    }

    /** E-9 & E-13: L1-guarded internal reconciliation port beside WorkspaceAuthority. */
    fun reconciliationPort(
        fleet: PagesCapabilities,
        expectedRoutineDigests: Map<String, String>? = null,
    ): WitnessReconciliationPort {
        val underlying = rawReconciliationPort(expectedRoutineDigests)
        return AdmittedReconciliationPort(fleet, ::checkedAdmission, underlying)
    }

    /** E-13: L1-guarded RecoveryEvidence adapter backed by the enrolled witness. */
    fun recoveryEvidence(
        fleet: PagesCapabilities,
        expectedRoutineDigests: Map<String, String>? = null,
    ): RecoveryEvidence = WitnessRecoveryEvidenceAdapter(reconciliationPort(fleet, expectedRoutineDigests))

    private fun rawReconciliationPort(expectedRoutineDigests: Map<String, String>?): WitnessReconciliationPort =
        when (val location = target.location) {
            is WitnessLocation.Directory -> {
                DirectoryRuntime(location, boot.identity).reconciliationPort()
            }

            is WitnessLocation.Postgres -> {
                val db = runtimeConnection(location, checkNotNull(target.credentialRef), checkNotNull(boot.role))
                PostgresCustodyExtension(db, boot.databasePin(), expectedRoutineDigests)
            }
        }

    internal fun checkedAdmission(): ServingAdmission {
        val proof = ServingReceipt.read(registry, installation, target.location)
        check(proof.pin == boot.pin && proof.identity == boot.identity && proof.epoch == boot.epoch)
        check(proof.admission == boot.admission && proof.role == boot.role && proof.primary == boot.primary)
        check(proof.participantPrimaries == boot.participantPrimaries)
        return ServingAdmission(
            registry,
            proof.pin,
            proof.identity,
            proof.witness,
            proof.epoch,
            proof.admission,
            replay(proof),
        )
    }

    private fun replay(receipt: ServingReceipt): ((WitnessEntry) -> Unit) -> WitnessHead =
        when (val location = target.location) {
            is WitnessLocation.Directory -> {
                receipt.directory()
            }

            is WitnessLocation.Postgres -> {
                val source = runtimeConnection(location, checkNotNull(target.credentialRef), checkNotNull(receipt.role))
                PostgresWitness(source, receipt.databasePin())::replay
            }
        }

    private fun runtimeConnection(
        postgres: WitnessLocation.Postgres,
        reference: String,
        login: String,
    ): DriverManagerDataSource {
        require(witnessMount.isAbsolute && witnessMount.toRealPath() == witnessMount)
        val path = witnessMount.resolve(reference).toRealPath()
        require(path.startsWith(witnessMount) && Files.isRegularFile(path, NOFOLLOW_LINKS))
        val certificate = witnessMount.resolve("root.crt").toRealPath()
        require(certificate.startsWith(witnessMount) && Files.isRegularFile(certificate, NOFOLLOW_LINKS))
        val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(LIMIT + 1) }
        try {
            require(bytes.size in 1..LIMIT)
            val credentials = WitnessCoordinates.document(bytes)
            require(credentials.keys == setOf("username", "password") && credentials["username"] == login)
            val secret = checkNotNull(credentials["password"] as? String).also { check(it.isNotEmpty()) }
            val endpoint = URI("postgresql", null, postgres.host, postgres.port, "/${postgres.database}", null, null)
            val url = "jdbc:${endpoint.toASCIIString()}?$TLS"
            return DriverManagerDataSource(url, login, secret).apply {
                val pins = Properties()
                pins.setProperty("sslrootcert", certificate.toString())
                setConnectionProperties(pins)
            }
        } finally {
            bytes.fill(0)
        }
    }

    private companion object {
        const val LIMIT = 65_536
        const val TLS = "targetServerType=primary&sslmode=verify-full&socketTimeout=5&connectTimeout=5"
    }
}
