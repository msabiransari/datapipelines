package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RecordReportRequest
import co.datapipelines.pages.witness.ReportParticipant
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WorkspacePrefix
import java.util.UUID

/**
 * `dp-pages-store recovery-evidence --workspace <uuid> [--binding <uuid>...] --manifest <path>` (A3, Section E). Records
 * one immutable report, and only after the signed chain, the journal and the restored databases all tell the same story
 * about the workspace that the witness holds.
 */
internal class RecoveryEvidenceCommand(
    private val profile: StoreProfile,
    private val mounts: MountedCredentials,
    private val backend: DeploymentWitness,
    private val environment: Map<String, String>,
) {
    fun execute(
        action: StoreAction.Evidence,
        record: EnrollmentRecord,
    ): String {
        val deadline = OperationDeadline(TimeoutEnv.parseJobTimeout(environment))
        val scope = ContinuityScope(profile.installation, action.workspace)
        val trust = ManifestTrust(profile)
        val terminal = trust.open(action.manifest, action.workspace)
        val held = observeHeld(scope)
        val ledger = JournalLedger(backend.history(scope))
        requireHistory(ledger.lastEffect <= terminal.payload.sequence)
        val chain =
            ArchiveAccess.open(profile, mounts).use { archive ->
                contradicting { ManifestChain.verify(terminal, trust, ledger, archive, deadline) }
            }
        requireHistory(coversExactly(action.bindings, chain.bindings))
        val bindings = record.bindings.keys.filter { it.workspaceId == action.workspace }
        val directory = ParticipantDirectory(profile, mounts, bindings)
        contradicting { RestoredParticipants(scope, directory, deadline).verify(chain, held.markers) }
        return record(action, held, chain)
    }

    private class Held(
        val prefix: WorkspacePrefix,
        val generation: UUID,
        val position: UUID,
        val markers: ParticipantMarkers,
    )

    private fun observeHeld(scope: ContinuityScope): Held {
        val prefix = backend.workspaces.observe(scope)
        requireHistory(prefix.state == WorkspacePrefix.State.HELD && prefix.pending == null)
        return Held(prefix, held(prefix.holdGeneration), held(prefix.position), held(prefix.markers))
    }

    private fun <T : Any> held(value: T?): T = value ?: throw StoreRefusal(StoreFailure.HOLD)

    /** Evidence that does not even decode contradicts the witness just as much as evidence that decodes to something else. */
    private fun <T> contradicting(verify: () -> T): T =
        try {
            verify()
        } catch (refusal: StoreRefusal) {
            throw refusal
        } catch (_: IllegalArgumentException) {
            throw StoreRefusal(StoreFailure.HOLD)
        } catch (_: IllegalStateException) {
            throw StoreRefusal(StoreFailure.HOLD)
        }

    private fun record(
        action: StoreAction.Evidence,
        held: Held,
        chain: ManifestChain,
    ): String {
        val custody = backend.custodyWriter?.invoke() ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        val manifest = chain.terminal.manifest.jwsSha256
        val evidence =
            custody.recordReport(
                RecordReportRequest(
                    expectedHead = held.prefix.deployment,
                    evidenceId = UUID.randomUUID(),
                    workspaceId = action.workspace,
                    holdGeneration = held.generation,
                    holdPosition = held.position,
                    markers = held.markers,
                    participants =
                        participants(
                            chain,
                            held.markers.metadata.store
                                ?.bindingId,
                        ),
                    manifestDigest = manifest,
                ),
            )
        return WitnessCoordinates
            .encode(
                mapOf(
                    "evidence_id" to evidence.toString(),
                    "workspace_id" to action.workspace.toString(),
                    "hold_generation" to held.generation.toString(),
                    "manifest_digest" to manifest,
                ),
            ).decodeToString()
    }

    /** One entry per participant over the whole chain, from where its base began to where its last manifest ended. */
    private fun participants(
        chain: ManifestChain,
        active: UUID?,
    ): List<ReportParticipant> =
        chain.links
            .flatMap { it.payload.participants }
            .groupBy { it.role to it.bindingId }
            .values
            .map { parts ->
                val last = parts.last()
                ReportParticipant(
                    role = last.role,
                    bindingId = last.bindingId,
                    generation = last.generation,
                    activeAtHold = last.bindingId == null || last.bindingId == active,
                    startLsn = parts.first().startLsn,
                    endLsn = last.endLsn,
                )
            }.sortedWith(compareBy({ it.role }, { it.bindingId?.toString().orEmpty() }))
}

/** An omitted list means every binding of the interval. A given list has to be that same set, each one named once. */
internal fun coversExactly(
    requested: List<UUID>,
    derived: Set<UUID>,
): Boolean = requested.isEmpty() || (requested.size == derived.size && requested.toSet() == derived)
