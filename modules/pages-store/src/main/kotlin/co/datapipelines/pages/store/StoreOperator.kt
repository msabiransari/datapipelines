package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.witness.CustodyFile
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.LegacyRegistry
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
        if (action is StoreAction.Migrate) legacyRegistry()?.let { return convertAndMigrate(it, args) }
        val record = existing()
        if (action is StoreAction.Enroll) return enroll(record)
        if (record == null) {
            checkVirgin()
            throw StoreRefusal(StoreFailure.REQUIRED)
        }
        return performEnrolled(action, record, args)
    }

    private fun performEnrolled(
        action: StoreAction,
        record: EnrollmentRecord,
        args: Array<String>,
    ): String =
        when (action) {
            is StoreAction.RestoreWitness -> {
                require(action.installation == profile.installation)
                reconstruct(record)
            }

            is StoreAction.Hold -> {
                verifyActive(record)
                val hold =
                    WorkspaceHold(
                        backend.workspaces,
                        { scope, bindingId -> probeBoundContentMarker(record, scope, bindingId) },
                    ) { scope -> StockMetadata.read(profile, mounts) { WorkspaceObservation.inspect(it, scope) } }
                hold.apply(ContinuityScope(profile.installation, action.workspace))
            }

            is StoreAction.Successor -> {
                if (action is StoreAction.Migrate && MigrationCustody(registry).recovers(action.binding)) {
                    verifyRecoverable(record)
                } else {
                    verifyActive(record)
                }
                performSuccessor(record, args)
            }

            else -> {
                verifyActive(record)
                throw StoreRefusal(StoreFailure.UNAVAILABLE)
            }
        }

    private fun performSuccessor(
        record: EnrollmentRecord,
        args: Array<String>,
    ): String {
        val current = record.bindings.keys.filterTo(mutableSetOf()) { it.installationId == profile.installation }
        var output: String? = null
        SuccessorDispatch(mounts) { cmd, logins ->
            output =
                when (cmd) {
                    is StoreAction.Migrate -> {
                        migrateCommand().execute(cmd, record, logins)
                    }

                    is StoreAction.Backup -> {
                        BackupCommand(profile, mounts, backend, environment)
                            .execute(cmd, record, logins)
                    }

                    is StoreAction.Evidence -> {
                        RecoveryEvidenceCommand(profile, mounts, backend, environment)
                            .execute(cmd, record)
                    }
                }
        }.dispatch(args, profile, current)
        return output ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
    }

    private fun migrateCommand() =
        MigrateCommand(profile, authority, backend, environment, registry, publishPeers = ::publish)

    /** A format-1 registry admits nothing but the custodian-approved conversion. Every other command stays held. */
    private fun legacyRegistry(): LegacyRegistry? {
        val expected = authority.registry ?: return null
        if (Files.notExists(registry, NOFOLLOW_LINKS)) return null
        return try {
            RegistryReader.legacy(registry, expected)
        } catch (_: Exception) {
            throw StoreRefusal(StoreFailure.HOLD)
        }
    }

    private fun convertAndMigrate(
        legacy: LegacyRegistry,
        args: Array<String>,
    ): String {
        requireHistory(legacy.installation == profile.installation && legacy.witness == profile.witness.location)
        requireHistory(legacy.phase == EnrollmentPhase.ACTIVE && verifyLegacyDistribution())
        var output: String? = null
        SuccessorDispatch(mounts) { cmd, logins ->
            output = migrateCommand().executeLegacy(cmd as StoreAction.Migrate, legacy, logins, mounts)
        }.dispatch(args, profile, legacy.reservations.filterTo(mutableSetOf()) { it.installationId == profile.installation })
        return output ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
    }

    private fun verifyLegacyDistribution(): Boolean {
        val expected = authority.registry ?: return false
        val bytes = currentBytes()
        return verifiedOrFalse {
            backend.verifiedEnrollment(authority)
            authority.peers.forEach { peer ->
                requireHistory(Files.isRegularFile(peer, NOFOLLOW_LINKS) && !Files.isSameFile(registry, peer))
                requireHistory(Files.newInputStream(peer, NOFOLLOW_LINKS).use { it.readNBytes(MAX_RECORD + 1) }.contentEquals(bytes))
                verifyReceipt(peer, expected)
            }
        }
    }

    /** An accepted selection change may have been published without reaching every peer. Recovery finishes that itself. */
    private fun verifyRecoverable(record: EnrollmentRecord) {
        requireHistory(authority.registry != null && record.phase == EnrollmentPhase.ACTIVE)
        requireHistory(verifiedOrFalse { backend.verifiedEnrollment(authority) })
    }

    private fun probeBoundContentMarker(
        record: EnrollmentRecord,
        scope: ContinuityScope,
        bindingId: java.util.UUID,
    ): co.datapipelines.pages.ContentMarker? {
        val tuple =
            record.bindings.keys.singleOrNull {
                it.installationId == profile.installation && it.workspaceId == scope.workspaceId && it.bindingId == bindingId
            } ?: return null
        val endpoint = profile.targets.values.singleOrNull { it.database == tuple.target.server } ?: return null
        val readerRef = endpoint.readerRef ?: return null
        return mounts.login(CredentialPurpose.READER, readerRef) { user, password ->
            val ds =
                org.postgresql.ds.PGSimpleDataSource().apply {
                    serverNames = arrayOf(endpoint.database.host)
                    portNumbers = intArrayOf(endpoint.database.port)
                    databaseName = endpoint.database.database
                    targetServerType = "primary"
                    connectTimeout = PROBE_TIMEOUT_SECONDS
                    socketTimeout = PROBE_TIMEOUT_SECONDS
                }
            val q = "\"" + endpoint.database.schema.replace("\"", "\"\"") + "\""
            ds.getConnection(user, password).use { db ->
                db.prepareStatement("SELECT committed_sequence, epoch FROM $q.workspace_marker_view").use { st ->
                    st.executeQuery().use { rs ->
                        if (!rs.next()) return@login null
                        val gen =
                            backend.workspaces
                                .observe(scope)
                                .markers
                                ?.metadata
                                ?.store
                                ?.generation ?: 1L
                        co.datapipelines.pages.ContentMarker(
                            scope,
                            co.datapipelines.pages.StoreParticipant(bindingId, gen),
                            rs.getLong("committed_sequence"),
                            rs.getLong("epoch"),
                        )
                    }
                }
            }
        }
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
        verifiedOrFalse {
            backend.verifiedEnrollment(authority)
            authority.peers.forEach {
                requireHistory(Files.isRegularFile(it, NOFOLLOW_LINKS) && !Files.isSameFile(registry, it))
                RegistryReader.verified(it, expected)
                verifyReceipt(it, expected)
            }
        }

    private fun verifiedOrFalse(verify: () -> Unit): Boolean =
        try {
            verify()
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
        const val PROBE_TIMEOUT_SECONDS = 5
    }
}
