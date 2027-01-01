package co.datapipelines.pages.store

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/** Archives what a manifest will name. A physical source that several participants share is captured once. */
internal class ParticipantCapture(
    private val sessions: SourceSessions,
    private val archive: ArchiveStore,
    private val claim: ArchivePublicationClaim,
    private val deadline: OperationDeadline,
) {
    private val capture = "backups/${claim.workspaceId}/${"%012d".format(claim.sequence)}/${UUID.randomUUID()}"

    private class Extent(
        val timeline: Long,
        val start: Long,
        val end: Long,
        val objects: List<ManifestObjectRef>,
    )

    /** The local copy lives only until its archived bytes were read back. It sits beside the manifest, on the operator's disk. */
    fun base(
        proofs: List<ParticipantProof>,
        source: (ParticipantProof) -> PhysicalSource,
        workspace: Path,
        verifier: String,
    ): List<ManifestParticipant> {
        val stage = Files.createTempDirectory(Files.createDirectories(workspace), ".capture-", PRIVATE)
        try {
            return proofs.groupBy { it.systemIdentifier }.values.flatMap { sharing ->
                val physical = source(sharing.first())
                val captured = BaseCapture(sessions, physical, deadline).into(stage, verifier)
                val objects = upload(physical, captured)
                discard(captured.directory)
                switch(physical)
                val extent = Extent(captured.timeline, captured.start, captured.end, objects)
                sharing.map { describe(it, extent) }
            }
        } finally {
            discard(stage)
        }
    }

    fun continuation(
        proofs: List<ParticipantProof>,
        source: (ParticipantProof) -> PhysicalSource,
        previous: (ParticipantProof) -> ManifestParticipant,
    ): List<ManifestParticipant> =
        proofs.groupBy { it.systemIdentifier to previous(it).run { timeline to endLsn } }.values.flatMap { sharing ->
            val from = previous(sharing.first())
            val archived = WalContinuation(sessions, archive, deadline).extend(source(sharing.first()), from)
            val extent = Extent(archived.timeline, Lsn.parse(from.endLsn), archived.end, archived.objects.map(::reference))
            sharing.map { describe(it, extent) }
        }

    private fun describe(
        proof: ParticipantProof,
        extent: Extent,
    ): ManifestParticipant {
        val state = put(capture + proof.span.stateObject, ByteArrayInputStream(proof.state), proof.state.size.toLong())
        return ManifestParticipant(
            role = proof.span.role,
            bindingId = proof.span.binding,
            generation = proof.span.generation,
            systemIdentifier = proof.systemIdentifier,
            timeline = extent.timeline,
            startLsn = Lsn.format(extent.start),
            endLsn = Lsn.format(extent.end),
            objects = (extent.objects + state).sortedBy { it.key },
            receipts = proof.receipts,
        )
    }

    private fun upload(
        source: PhysicalSource,
        base: CapturedBase,
    ): List<ManifestObjectRef> {
        val prefix = "$capture/${source.systemIdentifier}"
        val tar = TarStream(base.directory)
        val files = listOf(base.manifest) + listOfNotNull(base.history)
        return files.map { file -> put("$prefix/${file.fileName}", Files.newInputStream(file), Files.size(file)) } +
            put("$prefix/${CapturedBase.TAR}", tar.open(), tar.length)
    }

    private fun put(
        key: String,
        content: InputStream,
        length: Long,
    ): ManifestObjectRef {
        val stored = content.use { archive.putImmutableObject(key, it, length, deadline) }
        if (stored.sizeBytes != length) throw StoreRefusal(StoreFailure.UNAVAILABLE)
        return reference(stored)
    }

    private fun reference(stored: StoredArchiveObject) = ManifestObjectRef(stored.objectId, stored.versionId, stored.sha256)

    /** Completes the segment the base ended in, so the custodian can archive it and a continuation can start there. */
    private fun switch(source: PhysicalSource) =
        sessions.open(source.endpoint, source.login).use { db ->
            db.prepareStatement("SELECT pg_catalog.pg_switch_wal()").use { it.executeQuery().close() }
        }

    private fun discard(directory: Path) {
        if (Files.exists(directory)) Files.walk(directory).use { found -> found.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }

    private companion object {
        val PRIVATE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
    }
}
