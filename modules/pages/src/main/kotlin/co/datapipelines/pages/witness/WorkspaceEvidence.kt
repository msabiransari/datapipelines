package co.datapipelines.pages.witness

import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.ContinuityPin
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.MetadataMarker
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.StoreParticipant
import co.datapipelines.pages.WorkspaceReservation
import java.util.UUID

/** Installation-wide sequence numbers order the journal. A workspace consumes only its own reserved sequence. */
internal data class WorkspaceEvidence(
    val position: UUID,
    val parent: UUID?,
    val markers: ParticipantMarkers,
    val operation: UUID? = null,
    val outcome: OperationOutcome? = null,
) {
    val scope get() = markers.metadata.scope

    fun encode(): ByteArray {
        val metadata = markers.metadata
        return WitnessCoordinates.encode(
            mapOf(
                "format" to 1L,
                "workspace_id" to scope.workspaceId.toString(),
                "position" to position.toString(),
                "parent" to parent?.toString(),
                "sequence" to metadata.committedSequence,
                "metadata_epoch" to metadata.epoch,
                "binding_id" to metadata.store?.bindingId?.toString(),
                "binding_generation" to metadata.store?.generation,
                "content_epoch" to markers.content?.epoch,
                "operation_id" to operation?.toString(),
                "outcome" to outcome?.name,
            ),
        )
    }

    fun reservation(before: WorkspaceEvidence): WorkspaceReservation =
        WorkspaceReservation(checkNotNull(operation), before.pin(), position, markers)

    fun pin(): ContinuityPin = ContinuityPin(position, markers)

    companion object {
        fun decode(entry: WitnessEntry): WorkspaceEvidence {
            val fields = WitnessCoordinates.document(entry.payload)
            val scope = ContinuityScope(entry.head.identity.installation, fields.id("workspace_id"))
            val store =
                fields["binding_id"]?.let { StoreParticipant(fields.id("binding_id"), fields.number("binding_generation")) }
            val sequence = fields.number("sequence")
            val metadata = MetadataMarker(scope, sequence, fields.number("metadata_epoch"), store)
            val content = store?.let { ContentMarker(scope, it, sequence, fields.number("content_epoch")) }
            val observed =
                WorkspaceEvidence(
                    fields.id("position"),
                    fields["parent"]?.let { fields.id("parent") },
                    ParticipantMarkers(metadata, content),
                    fields["operation_id"]?.let { fields.id("operation_id") },
                    fields["outcome"]?.let { OperationOutcome.valueOf(requireNotNull(it as? String)) },
                )
            require(observed.encode().contentEquals(entry.payload))
            return observed
        }

        private fun Map<String, Any?>.id(name: String): UUID = UUID.fromString(requireNotNull(this[name] as? String))

        private fun Map<String, Any?>.number(name: String): Long = requireNotNull(this[name] as? Long)
    }
}

internal fun zeroMarkers(scope: ContinuityScope): ParticipantMarkers = ParticipantMarkers(MetadataMarker(scope, 0L, 0L, null), null)
