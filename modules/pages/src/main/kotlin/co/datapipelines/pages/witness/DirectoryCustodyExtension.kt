package co.datapipelines.pages.witness

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.ParticipantMarkers
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.HexFormat
import java.util.UUID

/**
 * Custodian-side and writer-side implementation of the directory witness custody-v1 extension (Section E).
 * All state mutations serialize under [DirectoryWitness]'s exclusive `writer.lock`.
 */
class DirectoryCustodyExtension(
    private val root: Path,
    private val identity: WitnessIdentity,
) : WitnessReconciliationPort,
    WitnessCustodyWriter {
    private val witness = DirectoryWitness(root, identity)

    /** Write immutable cutover once under writer.lock; exact repeat is idempotent. */
    fun writeCutoverOnce(expected: WitnessHead): CutoverPin =
        witness.withExclusiveLock { dir ->
            val current = witness.currentUnlocked().head
            check(current == expected) { "Cutover head mismatch" }
            val existing = DirectoryCustodyFiles.readCutoverOrNull(dir)
            val pin = CutoverPin(expected.sequence, expected.digest)
            if (existing != null) {
                check(existing == pin) { "Immutable cutover mismatch" }
                return@withExclusiveLock existing
            }
            val bytes =
                WitnessCoordinates.encode(
                    mapOf("cutover_sequence" to pin.sequence, "cutover_digest" to pin.digest),
                )
            DirectoryCustodyFiles.writeAtomic(DirectoryCustodyFiles.cutoverPath(dir), bytes)
            pin
        }

    override fun recordReport(request: RecordReportRequest): UUID =
        witness.withExclusiveLock { dir ->
            val entries = DirectoryCustodyRules.replayOldestFirst(witness)
            if (!verifyConsistencyUnlocked(dir)) throw WitnessUnavailableException("Extension inconsistency")
            val tip = entries.last().head
            if (tip != request.expectedHead) throw WitnessHeadChangedException()
            requireSettledHold(entries, request)
            persistReport(dir, tip.sequence, request)
        }

    private fun requireSettledHold(
        entries: List<WitnessEntry>,
        request: RecordReportRequest,
    ) {
        val scope = ContinuityScope(identity.installation, request.workspaceId)
        val folded = DirectoryCustodyRules.foldWorkspace(scope, entries)
        val settled =
            WorkspacePrefix.reconstructionsComplete(entries) &&
                folded.state == WorkspacePrefix.State.HELD &&
                folded.holdGeneration == request.holdGeneration &&
                folded.position == request.holdPosition &&
                folded.pending == null
        if (!settled) throw WitnessRefusedException("Workspace not settled-held")
    }

    private fun persistReport(
        dir: Path,
        recordedSequence: Long,
        request: RecordReportRequest,
    ): UUID {
        val reports = DirectoryCustodyFiles.loadAllReports(dir)
        val consumed = DirectoryCustodyFiles.loadAllConsumed(dir)
        val inputsDigest =
            DirectoryCustodyCodecs.inputsDigest(
                identity.installation,
                request.workspaceId,
                request.holdGeneration,
                request.holdPosition,
                request.markers,
                request.participants,
                request.manifestDigest,
            )
        val live =
            reports
                .filter {
                    it.installation == identity.installation &&
                        it.workspaceId == request.workspaceId &&
                        it.holdGeneration == request.holdGeneration
                }.maxByOrNull { it.reportOrder }
        if (live != null && live.inputsDigest == inputsDigest) return live.evidenceId
        if (live != null && consumed.any { it.evidenceId == live.evidenceId }) {
            throw WitnessRefusedException("Live report already consumed")
        }
        val stored =
            StoredDirReport(
                evidenceId = request.evidenceId,
                installation = identity.installation,
                workspaceId = request.workspaceId,
                holdGeneration = request.holdGeneration,
                holdPosition = request.holdPosition,
                markers = request.markers,
                canonicalReleasePayload = WorkspacePrefix.releasePayload(request.evidenceId, request.holdPosition, request.markers),
                participants = request.participants,
                manifestDigest = request.manifestDigest,
                recordedSequence = recordedSequence,
                reportOrder = (live?.reportOrder ?: 0L) + 1L,
                inputsDigest = inputsDigest,
            )
        val target = DirectoryCustodyFiles.extDir(dir).resolve(DirectoryCustodyFiles.REPORTS_DIR).resolve("${request.evidenceId}.json")
        DirectoryCustodyFiles.writeAtomic(target, DirectoryCustodyCodecs.encodeReport(stored))
        return request.evidenceId
    }

    override fun appendRegisteredMigrationPin(
        expectedHead: WitnessHead,
        pin: RegisteredMigrationPin,
    ): WitnessHead =
        witness.withExclusiveLock { _ ->
            require(pin.installationId == identity.installation)
            val entries = DirectoryCustodyRules.replayOldestFirst(witness)
            val existing =
                entries.firstOrNull { entry ->
                    RegisteredMigrationPin.decode(entry)?.let {
                        it.workspaceId == pin.workspaceId &&
                            it.bindingId == pin.bindingId &&
                            it.bindingGeneration == pin.bindingGeneration
                    } == true
                }
            if (existing != null) {
                if (existing.payload.contentEquals(pin.encode())) return@withExclusiveLock existing.head
                throw WitnessRefusedException("Conflicting registered migration pin for generation")
            }
            val tip = entries.last()
            if (tip.head != expectedHead || tip.kind == WitnessKind.RETIRE) throw WitnessHeadChangedException()
            val frame =
                WitnessFrames.encode(
                    identity,
                    expectedHead,
                    expectedHead.fence,
                    WitnessKind.MEMBERSHIP,
                    pin.encode(),
                    format = WitnessFrames.MAX_FORMAT,
                )
            witness.publishRawFrameUnlocked(frame)
        }

    override fun findReport(evidenceId: UUID): WitnessReportRecord? =
        witness.withSharedLock { dir ->
            val cutover = DirectoryCustodyFiles.readCutoverOrNull(dir) ?: throw WitnessUnavailableException("Missing cutover")
            val entries = DirectoryCustodyRules.replayOldestFirst(witness)
            val reports = DirectoryCustodyFiles.loadAllReports(dir)
            val report = reports.firstOrNull { it.evidenceId == evidenceId } ?: return@withSharedLock null
            if (!DirectoryCustodyRules.isCurrent(report, reports, cutover, entries)) return@withSharedLock null
            val consumedBy = DirectoryCustodyFiles.loadAllConsumed(dir).firstOrNull { it.evidenceId == evidenceId }?.operationId
            WitnessReportRecord(
                evidenceId = report.evidenceId,
                installation = report.installation,
                workspaceId = report.workspaceId,
                holdGeneration = report.holdGeneration,
                holdPosition = report.holdPosition,
                markers = report.markers,
                canonicalReleasePayload = report.canonicalReleasePayload,
                participants = report.participants,
                manifestDigest = report.manifestDigest,
                consumedBy = consumedBy,
            )
        }

    override fun pendingOperation(evidenceId: UUID): UUID? =
        witness.withSharedLock { dir ->
            DirectoryCustodyFiles.readCutoverOrNull(dir) ?: throw WitnessUnavailableException("Missing cutover")
            DirectoryCustodyFiles.loadAllPending(dir).firstOrNull { it.evidenceId == evidenceId }?.operationId
        }

    override fun beginReconciliation(
        report: WitnessReportRecord,
        siteId: UUID,
        expectedRevision: Long,
        operationId: UUID,
    ): UUID =
        witness.withExclusiveLock { dir ->
            val cutover = DirectoryCustodyFiles.readCutoverOrNull(dir) ?: throw WitnessUnavailableException("Missing cutover")
            val entries = DirectoryCustodyRules.replayOldestFirst(witness)
            val reports = DirectoryCustodyFiles.loadAllReports(dir)
            val stored = reports.firstOrNull { it.evidenceId == report.evidenceId } ?: throw WitnessRefusedException("Unknown report")
            val matches =
                stored.installation == report.installation &&
                    stored.workspaceId == report.workspaceId &&
                    stored.holdGeneration == report.holdGeneration &&
                    stored.manifestDigest == report.manifestDigest &&
                    DirectoryCustodyRules.isCurrent(stored, reports, cutover, entries)
            if (!matches) throw WitnessRefusedException("Report not current or mismatched")
            val pending = DirectoryCustodyFiles.loadAllPending(dir)
            if (pending.any { it.operationId == operationId && it.evidenceId != report.evidenceId }) {
                throw WitnessRefusedException("Operation already bound to another report")
            }
            val existing = pending.firstOrNull { it.evidenceId == report.evidenceId }
            if (existing != null) {
                if (existing.siteId == siteId && existing.expectedRevision == expectedRevision) {
                    return@withExclusiveLock existing.operationId
                }
                throw WitnessRefusedException("Pending reconciliation mismatch")
            }
            val created = StoredDirPending(identity.installation, report.evidenceId, operationId, siteId, expectedRevision)
            val target = DirectoryCustodyFiles.extDir(dir).resolve(DirectoryCustodyFiles.PENDING_DIR).resolve("${report.evidenceId}.json")
            DirectoryCustodyFiles.writeAtomic(target, DirectoryCustodyCodecs.encodePending(created))
            operationId
        }

    override fun recordStep(
        operationId: UUID,
        key: String,
        value: ByteArray,
    ) {
        if (!ReconciliationStepBounds.KEY_PATTERN.matches(key) || value.size > ReconciliationStepBounds.MAX_VALUE_BYTES) {
            throw WitnessRefusedException("Step bounds exceeded")
        }
        witness.withExclusiveLock { dir ->
            val cutover = DirectoryCustodyFiles.readCutoverOrNull(dir) ?: throw WitnessUnavailableException("Missing cutover")
            val entries = DirectoryCustodyRules.replayOldestFirst(witness)
            val reports = DirectoryCustodyFiles.loadAllReports(dir)
            val pending =
                DirectoryCustodyFiles.loadAllPending(dir).firstOrNull { it.operationId == operationId }
                    ?: throw WitnessRefusedException("Unknown operation")
            val report = reports.firstOrNull { it.evidenceId == pending.evidenceId } ?: throw WitnessRefusedException("Missing report")
            val consumed = DirectoryCustodyFiles.loadAllConsumed(dir).any { it.evidenceId == pending.evidenceId }
            if (consumed || !DirectoryCustodyRules.isCurrent(report, reports, cutover, entries)) {
                throw WitnessRefusedException("Report not current or already consumed")
            }
            val existing = DirectoryCustodyFiles.loadStepsForOp(dir, operationId)
            val prior = existing[key]
            if (prior != null) {
                if (prior.contentEquals(value)) return@withExclusiveLock
                throw WitnessRefusedException("Conflicting step value")
            }
            if (existing.size >= ReconciliationStepBounds.MAX_STEPS_PER_OPERATION) {
                throw WitnessRefusedException("Max steps exceeded")
            }
            val keyFile = "${DirectoryCustodyFiles.sha256Hex(key.toByteArray())}.json"
            val target =
                DirectoryCustodyFiles
                    .extDir(dir)
                    .resolve(DirectoryCustodyFiles.STEPS_DIR)
                    .resolve(operationId.toString())
                    .resolve(keyFile)
            val bytes =
                WitnessCoordinates.encode(
                    mapOf("step_key" to key, "step_value_hex" to HexFormat.of().formatHex(value)),
                )
            DirectoryCustodyFiles.writeAtomic(target, bytes)
        }
    }

    override fun consumeReport(
        evidenceId: UUID,
        operationId: UUID,
    ) {
        witness.withExclusiveLock { dir ->
            val cutover = DirectoryCustodyFiles.readCutoverOrNull(dir) ?: throw WitnessUnavailableException("Missing cutover")
            val entries = DirectoryCustodyRules.replayOldestFirst(witness)
            val reports = DirectoryCustodyFiles.loadAllReports(dir)
            val report = reports.firstOrNull { it.evidenceId == evidenceId } ?: throw WitnessRefusedException("Missing report")
            if (!DirectoryCustodyRules.isCurrent(report, reports, cutover, entries)) {
                throw WitnessRefusedException("Report not current")
            }
            val pending = DirectoryCustodyFiles.loadAllPending(dir).firstOrNull { it.evidenceId == evidenceId }
            if (pending == null || pending.operationId != operationId) throw WitnessRefusedException("Pending mismatch")
            val consumed = DirectoryCustodyFiles.loadAllConsumed(dir).firstOrNull { it.evidenceId == evidenceId }
            if (consumed != null) {
                if (consumed.operationId == operationId) return@withExclusiveLock
                throw WitnessRefusedException("Consumed by another operation")
            }
            val target = DirectoryCustodyFiles.extDir(dir).resolve(DirectoryCustodyFiles.CONSUMED_DIR).resolve("$evidenceId.json")
            val payload = DirectoryCustodyCodecs.encodeConsumed(StoredDirConsumed(identity.installation, evidenceId, operationId))
            DirectoryCustodyFiles.writeAtomic(target, payload)
        }
    }

    override fun reconciledRelease(
        evidenceId: UUID,
        operationId: UUID,
        proposedPayload: ByteArray,
    ): WitnessHead =
        witness.withExclusiveLock { dir ->
            val cutover = DirectoryCustodyFiles.readCutoverOrNull(dir) ?: throw WitnessUnavailableException("Missing cutover")
            val entries = DirectoryCustodyRules.replayOldestFirst(witness)
            val reports = DirectoryCustodyFiles.loadAllReports(dir)
            val report = reports.firstOrNull { it.evidenceId == evidenceId } ?: throw WitnessRefusedException("Missing report")
            if (!DirectoryCustodyRules.isCurrent(report, reports, cutover, entries)) {
                throw WitnessRefusedException("Report not current")
            }
            val consumed = DirectoryCustodyFiles.loadAllConsumed(dir).firstOrNull { it.evidenceId == evidenceId }
            if (consumed == null || consumed.operationId != operationId) {
                throw WitnessRefusedException("Report not consumed by operation")
            }
            if (!report.canonicalReleasePayload.contentEquals(proposedPayload)) {
                throw WitnessRefusedException("Release payload mismatch")
            }
            val tip = entries.last().head
            val frame = WitnessFrames.encode(identity, tip, tip.fence, WitnessKind.RELEASE, proposedPayload)
            witness.publishRawFrameUnlocked(frame)
        }

    override fun operationView(
        evidenceId: UUID?,
        operationId: UUID?,
    ): WitnessOperationView? =
        witness.withSharedLock { dir ->
            val cutover = DirectoryCustodyFiles.readCutoverOrNull(dir) ?: throw WitnessUnavailableException("Missing cutover")
            val entries = DirectoryCustodyRules.replayOldestFirst(witness)
            val reports = DirectoryCustodyFiles.loadAllReports(dir)
            val pending = DirectoryCustodyFiles.loadAllPending(dir)
            val consumed = DirectoryCustodyFiles.loadAllConsumed(dir)
            val steps = DirectoryCustodyFiles.loadAllSteps(dir)
            if (!DirectoryCustodyRules.verifyConsistency(identity.installation, cutover, entries, reports, pending, consumed, steps)) {
                throw WitnessUnavailableException("Extension consistency failed")
            }
            val targetEid =
                evidenceId
                    ?: operationId?.let { op -> pending.firstOrNull { it.operationId == op }?.evidenceId }
                    ?: return@withSharedLock null
            val rep = reports.firstOrNull { it.evidenceId == targetEid } ?: return@withSharedLock null
            val pend = pending.firstOrNull { it.evidenceId == targetEid }
            if (operationId != null && pend?.operationId != operationId) return@withSharedLock null
            val relSeq =
                entries.firstOrNull { it.kind == WitnessKind.RELEASE && WorkspaceEvidence.decode(it).position == targetEid }?.head?.sequence
            WitnessOperationView(
                evidenceId = rep.evidenceId,
                operationId = pend?.operationId,
                workspaceId = rep.workspaceId,
                siteId = pend?.siteId,
                expectedRevision = pend?.expectedRevision,
                holdGeneration = rep.holdGeneration,
                manifestDigest = rep.manifestDigest,
                participants = rep.participants,
                steps = pend?.let { DirectoryCustodyFiles.loadStepsForOp(dir, it.operationId) }.orEmpty(),
                consumed = consumed.any { it.evidenceId == targetEid },
                current = DirectoryCustodyRules.isCurrent(rep, reports, cutover, entries),
                releasedAtSequence = relSeq,
            )
        }

    override fun liveOperation(workspaceId: UUID): LiveWorkspaceOperation? =
        witness.withSharedLock { dir ->
            val cutover = DirectoryCustodyFiles.readCutoverOrNull(dir) ?: throw WitnessUnavailableException("Missing cutover")
            val entries = DirectoryCustodyRules.replayOldestFirst(witness)
            val reports = DirectoryCustodyFiles.loadAllReports(dir)
            val pending = DirectoryCustodyFiles.loadAllPending(dir)
            val consumed = DirectoryCustodyFiles.loadAllConsumed(dir)
            val steps = DirectoryCustodyFiles.loadAllSteps(dir)
            if (!DirectoryCustodyRules.verifyConsistency(identity.installation, cutover, entries, reports, pending, consumed, steps)) {
                throw WitnessUnavailableException("Extension consistency failed")
            }
            val live =
                reports
                    .filter { it.workspaceId == workspaceId }
                    .sortedWith(compareByDescending<StoredDirReport> { it.recordedSequence }.thenByDescending { it.reportOrder })
                    .firstOrNull { DirectoryCustodyRules.isCurrent(it, reports, cutover, entries) }
                    ?: return@withSharedLock null
            val pend = pending.firstOrNull { it.evidenceId == live.evidenceId } ?: return@withSharedLock null
            LiveWorkspaceOperation(pend.evidenceId, pend.operationId, pend.siteId, pend.expectedRevision)
        }

    override fun lookupRegisteredMigrationPin(
        workspaceId: UUID,
        bindingId: UUID,
        bindingGeneration: Long,
    ): RegisteredMigrationPin? =
        witness.withSharedLock { _ ->
            DirectoryCustodyRules
                .replayOldestFirst(witness)
                .asReversed()
                .mapNotNull { RegisteredMigrationPin.decode(it) }
                .firstOrNull {
                    it.workspaceId == workspaceId &&
                        it.bindingId == bindingId &&
                        it.bindingGeneration == bindingGeneration
                }
        }

    override fun readCutover(): CutoverPin =
        witness.withSharedLock { dir ->
            if (!verifyConsistencyUnlocked(dir)) throw WitnessUnavailableException("Extension consistency failed")
            DirectoryCustodyFiles.readCutoverOrNull(dir) ?: throw WitnessUnavailableException("Missing cutover")
        }

    fun verifyConsistency(): Boolean = witness.withSharedLock { dir -> verifyConsistencyUnlocked(dir) }

    internal fun verifyConsistencyUnlocked(dir: Path): Boolean {
        val cutover = DirectoryCustodyFiles.readCutoverOrNull(dir) ?: return false
        val entries =
            if (witness.currentOrNullUnlocked() == null) {
                emptyList()
            } else {
                DirectoryCustodyRules.replayOldestFirst(witness)
            }
        return DirectoryCustodyRules.verifyConsistency(
            identity.installation,
            cutover,
            entries,
            DirectoryCustodyFiles.loadAllReports(dir),
            DirectoryCustodyFiles.loadAllPending(dir),
            DirectoryCustodyFiles.loadAllConsumed(dir),
            DirectoryCustodyFiles.loadAllSteps(dir),
        )
    }

    /**
     * Check whether the extension is installed (cutover exists) and permissions confine servingUser. Both reads share one
     * hold of the writer lock, so neither meets the temporary file of a write in progress.
     */
    fun verifyServingPermissions(servingUser: String) {
        val consistent =
            witness.withSharedLock { dir ->
                DirectoryCustodyFiles.verifyFileModes(dir, servingUser)
                verifyConsistencyUnlocked(dir)
            }
        if (!consistent) throw WitnessUnavailableException("Directory custody-v1 consistency failed")
    }
}
