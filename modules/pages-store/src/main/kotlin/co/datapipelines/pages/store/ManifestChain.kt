package co.datapipelines.pages.store

import java.io.ByteArrayInputStream
import java.io.OutputStream
import java.util.UUID

/** One published manifest and what the journal says it had to cover, participant by participant in the same order. */
internal class ManifestLink(
    val manifest: VerifiedManifest,
    val spans: List<ParticipantSpan>,
    /** The participant sequence before this link's first receipt. */
    val after: Long,
    /** The participant sequence at this link's head. */
    val through: Long,
) {
    val payload: BackupManifestPayload get() = manifest.payload

    fun participant(span: ParticipantSpan): ManifestParticipant? =
        payload.participants.singleOrNull { it.role == span.role && it.bindingId == span.binding }
}

/**
 * The complete signed chain behind one terminal manifest, oldest first. Every link is a completed publication, names a
 * head that the journal still holds, covers exactly the participants and receipts the journal lists, and continues its
 * predecessor's WAL without a gap. Every archived object was read again under its recorded identity.
 */
internal class ManifestChain private constructor(
    val links: List<ManifestLink>,
) {
    val terminal: ManifestLink get() = links.last()

    /** Every content binding that any interval of the chain served, detached ones included. */
    val bindings: Set<UUID> = links.flatMap { link -> link.spans.mapNotNull { it.binding } }.toSet()

    companion object {
        fun verify(
            terminal: VerifiedManifest,
            trust: ManifestTrust,
            ledger: JournalLedger,
            archive: ArchiveStore,
            deadline: OperationDeadline,
        ): ManifestChain {
            val workspace = terminal.payload.workspaceId
            val manifests = ArrayDeque(listOf(terminal))
            requirePublished(terminal, archive, deadline)
            while (true) {
                val digest = manifests.first().payload.previousDigest ?: break
                val done = archive.findCompletion(workspace, digest, deadline) ?: throw StoreRefusal(StoreFailure.HOLD)
                val bytes = archive.readObjectBytes(done.manifestObjectId, digest, deadline, done.manifestVersion)
                manifests.addFirst(trust.verify(bytes, workspace).also { requirePublished(it, archive, deadline) })
            }
            val links = link(manifests, ledger)
            links.forEachIndexed { index, link -> ArchivedLink(link, links.take(index), archive, deadline).verify() }
            return ManifestChain(links)
        }

        /** An unfinished claim never made its manifest discoverable, whoever holds a copy of the file. */
        private fun requirePublished(
            manifest: VerifiedManifest,
            archive: ArchiveStore,
            deadline: OperationDeadline,
        ) {
            val payload = manifest.payload
            val done = archive.findCompletion(payload.workspaceId, manifest.jwsSha256, deadline)
            requireHistory(done != null && done.operationId == payload.operationId && done.previousDigest == payload.previousDigest)
        }

        private fun link(
            manifests: List<VerifiedManifest>,
            ledger: JournalLedger,
        ): List<ManifestLink> {
            requireHistory(manifests.all { ledger.matches(it.payload) })
            return manifests.mapIndexed { index, manifest ->
                val sequence = manifest.payload.sequence
                val before = manifests.getOrNull(index - 1)?.payload?.sequence
                requireHistory(before == null || before <= sequence)
                val spans = if (before == null) ledger.base(sequence) else ledger.continuation(before, sequence)
                val expected = spans.map { listOf(it.role, it.binding, it.generation, it.receipts) }
                val signed =
                    manifest.payload.participants.map { part ->
                        listOf(part.role, part.bindingId, part.generation, part.receipts?.run { firstSequence to lastSequence })
                    }
                requireHistory(signed == expected)
                ManifestLink(manifest, spans, before?.let(ledger::committed) ?: 0L, ledger.committed(sequence))
            }
        }
    }
}

/** Checks one link's objects against the archive: exact bytes, exact versions, and exactly the WAL its positions claim. */
private class ArchivedLink(
    private val link: ManifestLink,
    private val ancestors: List<ManifestLink>,
    private val archive: ArchiveStore,
    private val deadline: OperationDeadline,
) {
    private val read = mutableMapOf<ManifestObjectRef, StoredArchiveObject>()

    fun verify() =
        link.spans.forEach { span ->
            val part = checkNotNull(link.participant(span))
            val states = part.objects.filter { it.key.endsWith(span.stateObject) }
            requireHistory(states.size == 1)
            val physical = part.objects - states.toSet()
            part.objects.forEach(::readBack)
            val prior = ancestors.lastOrNull()?.participant(span)
            if (prior == null) {
                requireHistory(ancestors.isEmpty() || (span.binding != null && ancestors.none { it.participant(span) != null }))
                base(part, physical)
            } else {
                continuation(part, physical, prior)
            }
        }

    private fun readBack(reference: ManifestObjectRef): StoredArchiveObject =
        read.getOrPut(reference) {
            archive
                .readObject(reference.key, reference.versionId, deadline, OutputStream.nullOutputStream())
                .also { requireHistory(it.sha256 == reference.sha256) }
        }

    private fun base(
        part: ManifestParticipant,
        physical: List<ManifestObjectRef>,
    ) {
        val prefix = physical.first().key.substringBeforeLast('/')
        val history = if (part.timeline > 1L) listOf(WalNames.history(part.timeline)) else emptyList()
        val names = listOf(CapturedBase.MANIFEST, CapturedBase.TAR) + history
        requireHistory(prefix.endsWith("/${part.systemIdentifier}"))
        requireHistory(physical.map { it.key }.toSet() == names.map { "$prefix/$it" }.toSet())
        val manifest = physical.single { it.key == "$prefix/${CapturedBase.MANIFEST}" }
        val bytes = archive.readObjectBytes(manifest.key, manifest.sha256, deadline, manifest.versionId)
        val range = BackupRange.read(ByteArrayInputStream(bytes))
        requireHistory(range.timeline == part.timeline)
        requireHistory(Lsn.format(range.start) == part.startLsn && Lsn.format(range.end) == part.endLsn)
    }

    private fun continuation(
        part: ManifestParticipant,
        physical: List<ManifestObjectRef>,
        from: ManifestParticipant?,
    ) {
        requireHistory(from != null && part.systemIdentifier == from.systemIdentifier && part.startLsn == from.endLsn)
        val changed = part.timeline != from?.timeline
        val key = { name: String -> WalNames.key(part.systemIdentifier, name) }
        val history = if (changed) history(part, physical.singleOrNull { it.key == key(WalNames.history(part.timeline)) }) else null
        val start = Lsn.parse(part.startLsn)
        val end = Lsn.parse(part.endLsn)
        requireHistory(history == null || (from != null && history.contains(from.timeline, start)))
        val segments = physical.filter { it.key != key(WalNames.history(part.timeline)) }
        val sizes = segments.map { readBack(it).sizeBytes }.distinct()
        requireHistory(if (segments.isEmpty()) start == end else sizes.size == 1 && sizes.single() > 0L)
        if (segments.isEmpty()) return
        val expected = WalNames.range(history ?: TimelineHistory(part.timeline, emptyList()), start, end, sizes.single())
        requireHistory(segments.map { it.key } == expected.map(key).sorted())
    }

    private fun history(
        part: ManifestParticipant,
        reference: ManifestObjectRef?,
    ): TimelineHistory {
        requireHistory(reference != null)
        val file = checkNotNull(reference)
        val text = archive.readObjectBytes(file.key, file.sha256, deadline, file.versionId).decodeToString()
        return TimelineHistory.parse(part.timeline, text)
    }
}
