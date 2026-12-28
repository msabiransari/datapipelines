package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.witness.CustodyFile
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.ServingReceipt
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessLocation
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.Duration

/** Host intent and independent evidence are required even when all participant databases are empty. */
internal class StoreOperator(
    private val profile: StoreProfile,
    private val mounts: MountedCredentials,
    private val environment: Map<String, String>,
    private val proveEmpty: () -> Unit = { StockMetadata.requireEmpty(profile, mounts) },
) {
    private val authority = EnrollmentAuthority.verified(mounts.operator(profile.operator), profile)
    private val backend by lazy { DeploymentWitness.connect(profile, authority.pins, mounts) }
    private val registry = profile.enrollment

    fun perform(
        action: StoreAction,
        args: Array<String>,
    ): String {
        if (action is StoreAction.Enroll) require(action.installation == profile.installation)
        if (action is StoreAction.Retire && Files.exists(registry, NOFOLLOW_LINKS)) {
            require(action.installation == profile.installation)
            return retire()
        }
        val record = existing()
        if (action is StoreAction.Enroll) {
            return enroll(record)
        }
        if (record == null) {
            checkVirgin()
            throw StoreRefusal(StoreFailure.REQUIRED)
        }
        if (action is StoreAction.RestoreWitness) {
            require(action.installation == profile.installation)
            return reconstruct(record)
        }
        verifyActive(record)
        if (action is StoreAction.Hold) {
            val hold =
                WorkspaceHold(
                    backend.workspaces,
                ) { scope -> StockMetadata.read(profile, mounts) { WorkspaceObservation.inspect(it, scope) } }
            return hold.apply(ContinuityScope(profile.installation, action.workspace))
        }
        if (action is StoreAction.Successor) {
            val current = record.bindings.keys.filterTo(mutableSetOf()) { it.installationId == profile.installation }
            SuccessorDispatch(mounts).dispatch(args, profile, current)
        }
        throw StoreRefusal(StoreFailure.UNAVAILABLE)
    }

    private fun retire(): String =
        try {
            val expected = checkNotNull(authority.registry)
            val command =
                RetirementCustody(
                    registry,
                    IsolationControl(authority, profile.operator, mounts)::verify,
                    ::publish,
                )
            command.retire(expected, profile.installation).envelope()
        } catch (_: Exception) {
            throw StoreRefusal(StoreFailure.HOLD)
        }

    private fun reconstruct(record: EnrollmentRecord): String {
        val pin = authority.registry ?: throw StoreRefusal(StoreFailure.HOLD)
        requireHistory(record.phase == EnrollmentPhase.ACTIVE)
        val verified =
            try {
                authority.peers.forEach { RegistryReader.verified(it, pin) }
                val prior = backend.verifiedEnrollment(authority, recovering = true)
                backend.verifyCustodyIfPresent()
                backend.reconstruction.rebuild(prior, authority.epoch, profile.operator)
            } catch (_: Exception) {
                throw StoreRefusal(StoreFailure.HOLD)
            }
        return WitnessCoordinates
            .encode(
                mapOf(
                    "installation_id" to record.installation.toString(),
                    "hold_generation" to verified.generation.toString(),
                    "epoch" to verified.committed.fence,
                    "original_head" to verified.original.digest,
                    "verified_head" to verified.committed.digest,
                ),
            ).decodeToString()
    }

    private fun verifyActive(record: EnrollmentRecord) {
        val expected = authority.registry ?: throw StoreRefusal(StoreFailure.HOLD)
        requireHistory(record.phase == EnrollmentPhase.ACTIVE)
        requireHistory(verifyDistribution(expected))
    }

    private fun verifyDistribution(expected: RegistryPin): Boolean =
        try {
            backend.verifiedEnrollment(authority)
            authority.peers.forEach {
                requireHistory(Files.isRegularFile(it, NOFOLLOW_LINKS) && !Files.isSameFile(registry, it))
                RegistryReader.verified(it, expected)
                verifyReceipt(it, expected)
            }
            true
        } catch (_: IllegalStateException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: java.io.IOException) {
            false
        }

    private fun existing(): EnrollmentRecord? {
        val expected = authority.registry
        if (Files.notExists(registry, NOFOLLOW_LINKS)) {
            requireHistory(expected == null)
            return null
        }
        val record =
            try {
                if (expected == null) requireNotNull(RegistryCodec.decode(currentBytes())) else RegistryReader.verified(registry, expected)
            } catch (_: IllegalArgumentException) {
                throw StoreRefusal(StoreFailure.HOLD)
            } catch (_: IllegalStateException) {
                throw StoreRefusal(StoreFailure.HOLD)
            }
        requireHistory(record.installation == profile.installation && record.witness == profile.witness.location)
        return record
    }

    private fun currentBytes(): ByteArray {
        require(registry.toRealPath() == registry && Files.isRegularFile(registry, NOFOLLOW_LINKS))
        return Files.newInputStream(registry, NOFOLLOW_LINKS).use { it.readNBytes(MAX_RECORD + 1) }
    }

    private fun enroll(record: EnrollmentRecord?): String {
        if (authority.registry != null) {
            verifyActive(requireNotNull(record))
            throw StoreRefusal(StoreFailure.CONFLICT, profile.installation)
        }
        val initial =
            EnrollmentRecord(1L, profile.installation, EnrollmentPhase.ENROLLING, false, profile.witness.location, emptyMap(), emptyList())
        val pin =
            if (record == null) {
                checkVirgin()
                RegistryCustodian(registry).first(initial)
            } else {
                RegistryReader.pin(record)
            }
        val activation = EnrollmentActivation(registry, initial, backend.identity, authority.epoch, authority.admission)
        val receipt =
            activation.activate(
                pin,
                backend.seed,
                { EnrollmentFleet.read(environment) },
                { request ->
                    val channel = EnrollmentChannel(Path.of(environment.getValue("DP_PAGES_ENROLLMENT_SOCKET")))
                    channel.receive(request, Duration.ofSeconds(DERIVATION_SECONDS))
                },
                ::publish,
            )
        val location = profile.witness.location
        if (location is WitnessLocation.Directory) {
            DirectoryCustodyExtension(location.path, backend.identity).writeCutoverOnce(receipt)
        }
        return WitnessCoordinates.encode(mapOf("installation_id" to receipt.identity.installation.toString())).decodeToString()
    }

    private fun publish(pin: RegistryPin): List<Path> {
        val bytes = currentBytes()
        RegistryReader.verified(registry, pin)
        authority.peers.forEach { peer ->
            CustodyFile.publish(peer, bytes) { RegistryReader.verified(registry, pin) }
            CustodyFile.publish(receiptFile(peer), authority.receipt(pin)) { RegistryReader.verified(peer, pin) }
        }
        authority.peers.forEach { peer ->
            RegistryReader.verified(peer, pin)
            verifyReceipt(peer, pin)
        }
        return authority.peers
    }

    private fun receiptFile(peer: Path): Path = peer.resolveSibling("${peer.fileName}.admission")

    private fun verifyReceipt(
        peer: Path,
        pin: RegistryPin,
    ) {
        val receipt = ServingReceipt.read(peer, profile.installation, profile.witness.location)
        requireHistory(receipt.pin == pin && receipt.identity.witness.toString() == authority.pins["witness_id"])
        val bytes = Files.newInputStream(receiptFile(peer), NOFOLLOW_LINKS).use { it.readNBytes(MAX_RECORD + 1) }
        requireHistory(bytes.contentEquals(authority.receipt(pin)))
    }

    private fun checkVirgin() {
        requireHistory(authority.phase == EnrollmentAuthority.History.VIRGIN && backend.read() == null)
        requireHistory(authority.peers.all { Files.notExists(it, NOFOLLOW_LINKS) && Files.notExists(receiptFile(it), NOFOLLOW_LINKS) })
        val sidecar = registry.resolveSibling("${registry.fileName}.attempt.json")
        requireHistory(Files.notExists(sidecar, NOFOLLOW_LINKS))
        proveEmpty()
    }

    private companion object {
        const val DERIVATION_SECONDS = 30L
        const val MAX_RECORD = 1_048_576
    }
}
