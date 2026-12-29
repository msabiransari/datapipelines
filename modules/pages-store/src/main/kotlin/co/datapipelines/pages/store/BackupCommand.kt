package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WorkspacePrefix
import java.io.ByteArrayInputStream
import java.nio.file.Path
import java.util.UUID

/**
 * `dp-pages-store backup --workspace <uuid> --manifest <path> [--previous <path>]` (A3). The deadline is parsed before
 * anything else happens, and no source is contacted before its grant is held.
 */
internal class BackupCommand(
    private val profile: StoreProfile,
    private val mounts: MountedCredentials,
    private val backend: DeploymentWitness,
    private val environment: Map<String, String>,
    private val beforePhysicalCapture: () -> Unit = {},
    private val verifier: String = "pg_verifybackup",
) {
    private val trust = ManifestTrust(profile)

    fun execute(
        action: StoreAction.Backup,
        record: EnrollmentRecord,
        logins: Map<String, DatabaseLogin>,
    ): String {
        val deadline = OperationDeadline(TimeoutEnv.parseJobTimeout(environment))
        trust.requireSigner()
        val request = Request(action, action.previous?.let { trust.open(it, action.workspace) })
        return ArchiveAccess.open(profile, mounts).use { archive ->
            archive.published(action.workspace, request.destination.toString(), request.previous?.jwsSha256, deadline)?.let {
                return@use replay(archive, it, request, deadline)
            }
            request.previous?.let { requireHistory(archive.findCompletion(action.workspace, it.jwsSha256, deadline) != null) }
            SourceSessions(environment).use { sessions ->
                capture(request, record, logins, Backing(archive, sessions, deadline))
            }
        }
    }

    private class Request(
        action: StoreAction.Backup,
        val previous: VerifiedManifest?,
    ) {
        val workspace: UUID = action.workspace
        val destination: Path = action.manifest.toAbsolutePath().normalize()
    }

    private class Backing(
        val archive: ArchiveStore,
        val sessions: SourceSessions,
        val deadline: OperationDeadline,
    )

    private class Witnessed(
        val prefix: WorkspacePrefix,
        val ledger: JournalLedger,
        val spans: List<ParticipantSpan>,
    )

    private fun capture(
        request: Request,
        record: EnrollmentRecord,
        logins: Map<String, DatabaseLogin>,
        backing: Backing,
    ): String {
        val before = observe(request)
        val bindings = record.bindings.keys.filter { it.workspaceId == request.workspace }
        val directory = ParticipantDirectory(profile, mounts, bindings)
        val addresses = before.spans.associate { it.binding to directory.of(it) }
        val (joining, continuing) = before.spans.partition { predecessor(request, it) == null }
        val bases = joining.map { addresses.getValue(it.binding).endpoint }.distinct()
        val ordinary = continuing.map { addresses.getValue(it.binding).endpoint }.distinct() - bases.toSet()
        backing.sessions.admitCapture(bases, ordinary, bindings)
        val (witnessed, proofs) = prove(request, before, addresses, backing)
        val claim = claim(request, witnessed, backing)
        val source = { proof: ParticipantProof ->
            val address = addresses.getValue(proof.span.binding)
            val login = logins[address.replication] ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
            PhysicalSource(proof.systemIdentifier, address.endpoint, login)
        }
        val capture = ParticipantCapture(backing.sessions, backing.archive, claim, backing.deadline)
        beforePhysicalCapture()
        val (fresh, existing) = proofs.partition { predecessor(request, it.span) == null }
        val basesTaken = if (fresh.isEmpty()) emptyList() else capture.base(fresh, source, request.destination.parent, verifier)
        val extended = capture.continuation(existing, source) { proof -> checkNotNull(predecessor(request, proof.span)) }
        val participants = BackupManifestPayload.sortedParticipants(basesTaken + extended)
        verifyCapture(request, witnessed, proofs, addresses, backing)
        return publish(request, claim, participants, backing)
    }

    /** A base needs a serving workspace. A continuation may also seal the settled state that a hold preserved. */
    private fun observe(request: Request): Witnessed {
        val scope = ContinuityScope(profile.installation, request.workspace)
        val prefix = backend.workspaces.observe(scope)
        val admitted = if (request.previous == null) setOf(WorkspacePrefix.State.READY) else CONTINUABLE
        requireHistory(prefix.state in admitted && prefix.pending == null && prefix.markers != null)
        val history = backend.history(scope)
        requireHistory(history.headAt(prefix.deployment.sequence) == prefix.deployment)
        val ledger = JournalLedger(history)
        val previous = request.previous?.payload
        requireHistory(previous == null || (ledger.matches(previous) && previous.sequence <= prefix.deployment.sequence))
        val spans =
            if (previous == null) {
                ledger.base(prefix.deployment.sequence)
            } else {
                ledger.continuation(previous.sequence, prefix.deployment.sequence)
            }
        if (previous != null) {
            val attached =
                ledger
                    .step(previous.sequence)
                    .markers.metadata.store
                    ?.bindingId
            spans.filter { predecessor(request, it) == null }.forEach {
                requireHistory(it.binding != null && it.binding != attached)
            }
        }
        return Witnessed(prefix, ledger, spans)
    }

    private fun predecessor(
        request: Request,
        span: ParticipantSpan,
    ): ManifestParticipant? =
        request.previous
            ?.payload
            ?.participants
            ?.singleOrNull { it.role == span.role && it.bindingId == span.binding }

    /**
     * Reads every participant while the witness stands still around the reads. A workspace that is being written to gets a
     * few more attempts. A disagreement that no write explains is a hold.
     */
    private fun prove(
        request: Request,
        first: Witnessed,
        addresses: Map<UUID?, ParticipantAddress>,
        backing: Backing,
    ): Pair<Witnessed, List<ParticipantProof>> {
        var witnessed = first
        repeat(ATTEMPTS) {
            val read = runCatching { witnessed.spans.map { read(request, it, addresses, witnessed, backing) } }
            val after = observe(request)
            if (after.prefix.position == witnessed.prefix.position) return witnessed to read.getOrThrow()
            requireHistory(after.spans.map { it.binding }.toSet() == addresses.keys)
            witnessed = after
        }
        throw StoreRefusal(StoreFailure.UNAVAILABLE)
    }

    private fun verifyCapture(
        request: Request,
        witnessed: Witnessed,
        proofs: List<ParticipantProof>,
        addresses: Map<UUID?, ParticipantAddress>,
        backing: Backing,
    ) {
        val after = observe(request)
        requireHistory(after.prefix.stamp() == witnessed.prefix.stamp())
        val sequence = witnessed.prefix.deployment.sequence
        requireHistory(after.ledger.step(sequence).head == witnessed.ledger.step(sequence).head)
        proofs.forEach { proof ->
            val current = read(request, proof.span, addresses, after, backing)
            requireHistory(current.systemIdentifier == proof.systemIdentifier && current.receipts == proof.receipts)
            requireHistory(current.state.contentEquals(proof.state))
        }
        requireHistory(observe(request).prefix.stamp() == after.prefix.stamp())
    }

    private fun read(
        request: Request,
        span: ParticipantSpan,
        addresses: Map<UUID?, ParticipantAddress>,
        witnessed: Witnessed,
        backing: Backing,
    ): ParticipantProof {
        val address = addresses.getValue(span.binding)
        val after =
            if (predecessor(request, span) ==
                null
            ) {
                0L
            } else {
                request.previous?.payload?.let { witnessed.ledger.committed(it.sequence) } ?: 0L
            }
        val scope = ContinuityScope(profile.installation, request.workspace)
        val proof =
            backing.sessions.open(address.endpoint, address.reader, backing.deadline.remaining()).use { db ->
                ParticipantProof.read(db, scope, span, address.endpoint.schema, after)
            }
        backing.sessions.confirm(address.endpoint, proof.systemIdentifier)
        return proof
    }

    /**
     * An interrupted request left its claim behind. It is resumed under its own head while the workspace has not moved
     * since, and never for participants that moved on without it.
     */
    private fun claim(
        request: Request,
        witnessed: Witnessed,
        backing: Backing,
    ): ArchivePublicationClaim {
        val head = witnessed.prefix.deployment
        val current = witnessed.ledger.step(head.sequence)
        val claim =
            backing.archive
                .reservePublication(
                    installationId = profile.installation,
                    workspaceId = request.workspace,
                    destination = request.destination.toString(),
                    previousDigest = request.previous?.jwsSha256,
                    witnessedOperationId = current.witnessed,
                    headDigest = head.digest,
                    headEpoch = head.fence,
                    headSequence = head.sequence,
                    deadline = backing.deadline,
                ).claim
        val claimed = witnessed.ledger.step(claim.headSequence)
        requireHistory(claimed.markers == current.markers && claimed.witnessed == claim.operationId)
        return claim
    }

    private fun publish(
        request: Request,
        claim: ArchivePublicationClaim,
        participants: List<ManifestParticipant>,
        backing: Backing,
    ): String {
        val payload =
            BackupManifestPayload(
                installationId = profile.installation,
                workspaceId = claim.workspaceId,
                headEpoch = claim.headEpoch,
                sequence = claim.headSequence,
                operationId = claim.operationId,
                headDigest = claim.headDigest,
                previousDigest = claim.previousDigest,
                participants = BackupManifestPayload.sortedParticipants(participants),
            )
        val signed = trust.sign(payload, mounts)
        val bytes = signed.jwsBytes
        val key = "manifests/${claim.workspaceId}/${"%012d".format(claim.sequence)}-${signed.jwsSha256}.jws"
        val stored = backing.archive.putImmutableObject(key, ByteArrayInputStream(bytes), bytes.size.toLong(), backing.deadline)
        val done = backing.archive.completePublication(claim, stored.objectId, stored.versionId, signed.jwsSha256, backing.deadline)
        PrivateFile.publish(request.destination, bytes)
        return reply(done, signed)
    }

    /** The published bytes are the answer to a repeated request, whatever has happened to the workspace since. */
    private fun replay(
        archive: ArchiveStore,
        done: ArchivePublicationCompletion,
        request: Request,
        deadline: OperationDeadline,
    ): String {
        val bytes = archive.readObjectBytes(done.manifestObjectId, done.manifestSha256, deadline, done.manifestVersion)
        val verified = trust.verify(bytes, request.workspace)
        PrivateFile.publish(request.destination, bytes)
        return reply(done, verified)
    }

    private fun reply(
        done: ArchivePublicationCompletion,
        manifest: VerifiedManifest,
    ): String =
        WitnessCoordinates
            .encode(
                mapOf(
                    "operation_id" to done.operationId.toString(),
                    "manifest_digest" to manifest.jwsSha256,
                    "head_digest" to manifest.payload.headDigest,
                    "sequence" to manifest.payload.sequence,
                ),
            ).decodeToString()

    private companion object {
        const val ATTEMPTS = 5
        val CONTINUABLE = setOf(WorkspacePrefix.State.READY, WorkspacePrefix.State.HELD)
    }
}
