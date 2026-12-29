package co.datapipelines.pages.store

import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessCoordinates
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * Custody confirmation sidecars around the authoritative enrollment registry (`A1` lines 138–150):
 * - `<registry>.migration-proposal.json`
 * - `<registry>.migration-confirm.json`
 * - `<registry>.migration-accepted.json`
 * - `<registry>.migration-superseded.json`
 * All mutations run under P3's exclusive nonblocking host custody lock.
 */
internal class MigrationCustody(
    private val registry: Path,
) {
    val proposalFile: Path = sibling(".migration-proposal.json")
    val confirmFile: Path = sibling(".migration-confirm.json")
    val acceptedFile: Path = sibling(".migration-accepted.json")
    val supersededFile: Path = sibling(".migration-superseded.json")

    private fun sibling(suffix: String): Path = registry.resolveSibling("${registry.fileName}$suffix")

    data class SidecarRecord(
        val operationId: UUID,
        val installationId: UUID,
        val expectedGeneration: Long,
        val expectedDigest: String,
        val replacementDigest: String,
        val replacementBytes: ByteArray,
        val affectedBinding: UUID?,
        val conversion: Boolean,
    )

    /**
     * Prepare or consume custodian consent for a selection change or format-1 -> format-2 conversion.
     * Returns the accepted replacement record once consent is durably accepted, or throws code-only `page.conflict`
     * after publishing a fresh proposal for `deploy/pages/confirm-migration`.
     */
    fun authorizeOrPublish(
        currentPin: RegistryPin,
        replacement: EnrollmentRecord,
        affectedBinding: UUID?,
        conversion: Boolean,
        publishAuthority: (RegistryPin, EnrollmentRecord) -> RegistryPin,
        distributePeers: (RegistryPin) -> Unit,
    ): RegistryPin {
        if (Files.exists(acceptedFile, NOFOLLOW_LINKS)) {
            val resolved = recoverAccepted(readSidecar(acceptedFile), currentPin, publishAuthority, distributePeers)
            if (resolved != null) return resolved
        }
        val replacementBytes = RegistryCodec.encode(replacement)
        val replacementDigest = SignedManifest.sha256Hex(replacementBytes)
        if (Files.exists(confirmFile, NOFOLLOW_LINKS)) {
            return consumeConfirmation(
                currentPin,
                replacement,
                replacementBytes,
                replacementDigest,
                affectedBinding,
                conversion,
                publishAuthority,
                distributePeers,
            )
        }
        publishProposal(currentPin, replacement, replacementBytes, replacementDigest, affectedBinding, conversion)
        throw StoreRefusal(StoreFailure.CONFLICT)
    }

    @Suppress("LongParameterList")
    private fun consumeConfirmation(
        currentPin: RegistryPin,
        replacement: EnrollmentRecord,
        replacementBytes: ByteArray,
        replacementDigest: String,
        affectedBinding: UUID?,
        conversion: Boolean,
        publishAuthority: (RegistryPin, EnrollmentRecord) -> RegistryPin,
        distributePeers: (RegistryPin) -> Unit,
    ): RegistryPin {
        requireStore(Files.exists(proposalFile, NOFOLLOW_LINKS), StoreFailure.CONFLICT)
        val confirm = readSidecar(confirmFile)
        val proposal = readSidecar(proposalFile)
        val metadataOk =
            confirm.operationId == proposal.operationId &&
                confirm.installationId == replacement.installation &&
                confirm.expectedGeneration == currentPin.generation &&
                confirm.expectedDigest == currentPin.digest
        val payloadOk =
            confirm.replacementDigest == replacementDigest &&
                proposal.replacementDigest == replacementDigest &&
                confirm.replacementBytes.contentEquals(replacementBytes)
        val targetOk = confirm.affectedBinding == affectedBinding && confirm.conversion == conversion
        requireStore(metadataOk && payloadOk && targetOk, StoreFailure.CONFLICT)
        requireStore(!Files.exists(acceptedFile, NOFOLLOW_LINKS), StoreFailure.CONFLICT)
        Files.move(confirmFile, acceptedFile, ATOMIC_MOVE)
        syncParent()
        val published = publishAuthority(currentPin, replacement)
        distributePeers(published)
        cleanupAfterCompletion()
        return published
    }

    @Suppress("LongParameterList")
    private fun publishProposal(
        currentPin: RegistryPin,
        replacement: EnrollmentRecord,
        replacementBytes: ByteArray,
        replacementDigest: String,
        affectedBinding: UUID?,
        conversion: Boolean,
    ) {
        val payload =
            encodeSidecar(
                SidecarRecord(
                    operationId = UUID.randomUUID(),
                    installationId = replacement.installation,
                    expectedGeneration = currentPin.generation,
                    expectedDigest = currentPin.digest,
                    replacementDigest = replacementDigest,
                    replacementBytes = replacementBytes,
                    affectedBinding = affectedBinding,
                    conversion = conversion,
                ),
            )
        writeAtomic(proposalFile, payload)
    }

    /** Recover an already-accepted migration operation after crash or intervening generation advance. */
    private fun recoverAccepted(
        accepted: SidecarRecord,
        currentPin: RegistryPin,
        publishAuthority: (RegistryPin, EnrollmentRecord) -> RegistryPin,
        distributePeers: (RegistryPin) -> Unit,
    ): RegistryPin? {
        val currentRecord = RegistryReader.verified(registry, currentPin)
        val proposed = RegistryCodec.decode(accepted.replacementBytes)
        requireStore(currentPin.generation >= accepted.expectedGeneration, StoreFailure.HOLD)
        if (currentPin.generation == accepted.expectedGeneration) {
            requireStore(currentPin.digest == accepted.expectedDigest, StoreFailure.HOLD)
            val published = publishAuthority(currentPin, proposed)
            distributePeers(published)
            cleanupAfterCompletion()
            return published
        }
        val landed = checkAcceptedLanded(currentRecord, proposed, accepted)
        if (landed) {
            val nextGenMismatch =
                currentPin.generation == accepted.expectedGeneration + 1L &&
                    currentPin.digest != accepted.replacementDigest
            requireStore(!nextGenMismatch, StoreFailure.HOLD)
            distributePeers(currentPin)
            cleanupAfterCompletion()
            return currentPin
        }
        supersedeAccepted(accepted)
        return null
    }

    private fun supersedeAccepted(accepted: SidecarRecord) {
        if (Files.exists(proposalFile, NOFOLLOW_LINKS)) {
            val prop = runCatching { readSidecar(proposalFile) }.getOrNull()
            if (prop?.operationId == accepted.operationId) {
                Files.deleteIfExists(proposalFile)
                syncParent()
            }
        }
        Files.move(acceptedFile, supersededFile, ATOMIC_MOVE, REPLACE_EXISTING)
        syncParent()
    }

    private fun requireStore(
        condition: Boolean,
        failure: StoreFailure,
    ) {
        if (!condition) throw StoreRefusal(failure)
    }

    private fun checkAcceptedLanded(
        current: EnrollmentRecord,
        proposed: EnrollmentRecord,
        accepted: SidecarRecord,
    ): Boolean {
        if (accepted.conversion) {
            return proposed.bindings.all { (tuple, sel) ->
                val curSel = current.bindings[tuple]
                curSel != null && (curSel == sel || sel == SettlementPackage.HISTORICAL_UNKNOWN)
            }
        }
        val targetBinding = accepted.affectedBinding ?: return false
        val propEntry = proposed.bindings.entries.singleOrNull { it.key.bindingId == targetBinding } ?: return false
        val curEntry = current.bindings.entries.singleOrNull { it.key.bindingId == targetBinding } ?: throw StoreRefusal(StoreFailure.HOLD)
        if (curEntry.key != propEntry.key) throw StoreRefusal(StoreFailure.HOLD)
        return curEntry.value == propEntry.value
    }

    private fun cleanupAfterCompletion() {
        if (Files.exists(proposalFile, NOFOLLOW_LINKS)) {
            Files.deleteIfExists(proposalFile)
            syncParent()
        }
        if (Files.exists(acceptedFile, NOFOLLOW_LINKS)) {
            Files.deleteIfExists(acceptedFile)
            syncParent()
        }
    }

    private fun readSidecar(file: Path): SidecarRecord {
        val raw = Files.readAllBytes(file)
        val doc = WitnessCoordinates.document(raw)
        val opId = UUID.fromString(requireNotNull(doc["operation_id"] as? String))
        val instId = UUID.fromString(requireNotNull(doc["installation_id"] as? String))
        val expGen = requireNotNull(doc["expected_generation"] as? Long)
        val expDig = requireNotNull(doc["expected_digest"] as? String)
        val repDig = requireNotNull(doc["replacement_digest"] as? String)
        val repB64 = requireNotNull(doc["replacement_base64"] as? String)
        val repBytes =
            java.util.Base64
                .getDecoder()
                .decode(repB64)
        require(SignedManifest.sha256Hex(repBytes) == repDig)
        val affected = (doc["affected_binding"] as? String)?.let(UUID::fromString)
        val conv = requireNotNull(doc["conversion"] as? Boolean)
        return SidecarRecord(opId, instId, expGen, expDig, repDig, repBytes, affected, conv)
    }

    private fun encodeSidecar(record: SidecarRecord): ByteArray =
        WitnessCoordinates.encode(
            mapOf(
                "operation_id" to record.operationId.toString(),
                "installation_id" to record.installationId.toString(),
                "expected_generation" to record.expectedGeneration,
                "expected_digest" to record.expectedDigest,
                "replacement_digest" to record.replacementDigest,
                "replacement_base64" to
                    java.util.Base64
                        .getEncoder()
                        .encodeToString(record.replacementBytes),
                "affected_binding" to record.affectedBinding?.toString(),
                "conversion" to record.conversion,
            ),
        )

    private fun writeAtomic(
        target: Path,
        bytes: ByteArray,
    ) {
        val mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        val tmp = target.parent.resolve(".mig-${UUID.randomUUID()}.tmp")
        Files.createFile(tmp, mode)
        try {
            FileChannel.open(tmp, WRITE, NOFOLLOW_LINKS).use { ch ->
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) check(ch.write(buf) > 0)
                ch.force(true)
            }
            Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING)
            syncParent()
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun syncParent() {
        FileChannel.open(registry.parent, READ, NOFOLLOW_LINKS).use { it.force(true) }
    }

    companion object {
        fun addReservation(
            current: EnrollmentRecord,
            tuple: BindingTuple,
            selection: SettlementPackage,
        ): EnrollmentRecord =
            EnrollmentRecord(
                Math.incrementExact(current.generation),
                current.installation,
                current.phase,
                current.mixedRouting,
                current.witness,
                current.bindings + (tuple to selection),
                current.history,
            )

        fun updateSelection(
            current: EnrollmentRecord,
            tuple: BindingTuple,
            selection: SettlementPackage,
        ): EnrollmentRecord =
            EnrollmentRecord(
                Math.incrementExact(current.generation),
                current.installation,
                current.phase,
                current.mixedRouting,
                current.witness,
                current.bindings + (tuple to selection),
                current.history,
            )

        fun publishDirect(
            registry: Path,
            expected: RegistryPin,
            replacement: EnrollmentRecord,
        ): RegistryPin = RegistryCustodian(registry).update(expected) { replacement }

        /** Publishes a custodian-confirmed selection change on an existing active binding without bypassing phase/identity checks. */
        fun publishConfirmedSelection(
            registry: Path,
            expected: RegistryPin,
            replacement: EnrollmentRecord,
        ): RegistryPin {
            val before = RegistryReader.verified(registry, expected)
            check(replacement.generation == Math.incrementExact(before.generation))
            check(before.phase == co.datapipelines.pages.witness.EnrollmentPhase.ACTIVE && replacement.phase == before.phase)
            check(replacement.installation == before.installation && replacement.witness == before.witness)
            check(replacement.history == before.history && replacement.bindings.keys == before.bindings.keys)
            val bytes = RegistryCodec.encode(replacement)
            check(RegistryCodec.encode(RegistryCodec.decode(bytes)).contentEquals(bytes))
            val next = RegistryReader.pin(replacement)
            co.datapipelines.pages.witness.CustodyFile.publish(registry, bytes) {
                RegistryReader.verified(registry, expected)
            }
            RegistryReader.verified(registry, next)
            return next
        }
    }
}
