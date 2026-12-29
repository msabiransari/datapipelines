package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.witness.RecordReportRequest
import co.datapipelines.pages.witness.ReportParticipant
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WorkspacePrefix
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/**
 * Implements `dp-pages-store recovery-evidence --workspace <uuid> [--binding <uuid>...] --manifest <path>` (A3 & Section E).
 * Validates `DP_PAGES_STORE_JOB_TIMEOUT_SECONDS` before any archive or witness call, verifies the EdDSA signed manifest
 * and every referenced archive object, checks the settled hold, and records an immutable R1 report on the witness.
 */
internal class RecoveryEvidenceCommand(
    private val profile: StoreProfile,
    private val mounts: MountedCredentials,
    private val backend: DeploymentWitness,
    private val environment: Map<String, String>,
) {
    fun execute(action: StoreAction.Evidence): String {
        val deadline = OperationDeadline(TimeoutEnv.parseJobTimeout(environment))
        val verified = loadVerifiedManifest(action)
        val held = observeHeldWorkspace(action.workspace)
        verifyArchiveObjects(verified.payload, deadline)

        val activeBinding =
            held.markers.metadata.store
                ?.bindingId
        verifyBindingCoverage(verified.payload, action.bindings.toSet(), activeBinding)
        val reportParticipants = buildReportParticipants(verified.payload, activeBinding)
        val custody = backend.custodyWriter?.invoke() ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        val evidenceId =
            custody.recordReport(
                RecordReportRequest(
                    expectedHead = held.prefix.deployment,
                    evidenceId = UUID.randomUUID(),
                    workspaceId = action.workspace,
                    holdGeneration = held.holdGeneration,
                    holdPosition = held.holdPosition,
                    markers = held.markers,
                    participants = reportParticipants,
                    manifestDigest = verified.jwsSha256,
                ),
            )
        return WitnessCoordinates
            .encode(
                mapOf(
                    "evidence_id" to evidenceId.toString(),
                    "workspace_id" to action.workspace.toString(),
                    "hold_generation" to held.holdGeneration.toString(),
                    "manifest_digest" to verified.jwsSha256,
                ),
            ).decodeToString()
    }

    private data class HeldSnapshot(
        val prefix: WorkspacePrefix,
        val holdGeneration: UUID,
        val holdPosition: UUID,
        val markers: ParticipantMarkers,
    )

    private fun loadVerifiedManifest(action: StoreAction.Evidence): VerifiedManifest {
        val verificationKeys = BackupCommand.loadVerificationKeys(profile)
        requireHold(verificationKeys.isNotEmpty())
        val manifestPath = action.manifest.toAbsolutePath().normalize()
        requireHold(Files.isRegularFile(manifestPath, NOFOLLOW_LINKS))
        val rawManifest = Files.readAllBytes(manifestPath)
        val verified =
            try {
                SignedManifest.verify(rawManifest, verificationKeys)
            } catch (_: Exception) {
                throw StoreRefusal(StoreFailure.HOLD)
            }
        val payload = verified.payload
        requireHold(payload.installationId == profile.installation && payload.workspaceId == action.workspace)
        return verified
    }

    private fun observeHeldWorkspace(workspaceId: UUID): HeldSnapshot {
        val held = backend.workspaces.observe(ContinuityScope(profile.installation, workspaceId))
        requireHold(held.state == WorkspacePrefix.State.HELD && held.pending == null)
        val holdGen = held.holdGeneration
        val holdPos = held.position
        val markers = held.markers
        requireHold(holdGen != null && holdPos != null && markers != null)
        return HeldSnapshot(held, checkNotNull(holdGen), checkNotNull(holdPos), checkNotNull(markers))
    }

    private fun verifyArchiveObjects(
        payload: BackupManifestPayload,
        deadline: OperationDeadline,
    ) {
        BackupCommand.openArchiveStore(profile, mounts).use { archive ->
            payload.participants.forEach { part ->
                part.objects.forEach { obj ->
                    archive.readObjectBytes(obj.id, obj.sha256, deadline)
                }
            }
        }
    }

    private fun verifyBindingCoverage(
        payload: BackupManifestPayload,
        requestedBindings: Set<UUID>,
        activeBinding: UUID?,
    ) {
        val manifestBindings = payload.participants.mapNotNull { it.bindingId }.toSet()
        requireHold(manifestBindings.containsAll(requestedBindings))
        requireHold(activeBinding == null || activeBinding in manifestBindings)
    }

    private fun buildReportParticipants(
        payload: BackupManifestPayload,
        activeBinding: UUID?,
    ): List<ReportParticipant> =
        payload.participants.map { p ->
            val isActive = p.role == "metadata" || (p.bindingId != null && p.bindingId == activeBinding)
            ReportParticipant(
                role = p.role,
                bindingId = p.bindingId,
                generation = p.generation,
                activeAtHold = isActive,
                startLsn = p.startLsn,
                endLsn = p.endLsn,
            )
        }

    private fun requireHold(condition: Boolean) {
        if (!condition) throw StoreRefusal(StoreFailure.HOLD)
    }
}
