package co.datapipelines.pages.witness

import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.MetadataMarker
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.StoreParticipant
import java.util.HexFormat
import java.util.UUID

/** Canonical JSON codecs for directory custody-v1 records (split out of DirectoryCustodyFiles). */
internal object DirectoryCustodyCodecs {
    private val HEX = HexFormat.of()

    fun encodeReport(report: StoredDirReport): ByteArray =
        WitnessCoordinates.encode(
            mapOf(
                "evidence_id" to report.evidenceId.toString(),
                "installation_id" to report.installation.toString(),
                "workspace_id" to report.workspaceId.toString(),
                "hold_generation" to report.holdGeneration.toString(),
                "hold_position" to report.holdPosition.toString(),
                "markers" to encodeMarkers(report.markers),
                "canonical_release_payload_hex" to HEX.formatHex(report.canonicalReleasePayload),
                "participants" to report.participants.map { it.toMap() },
                "manifest_digest" to report.manifestDigest,
                "recorded_sequence" to report.recordedSequence,
                "report_order" to report.reportOrder,
                "inputs_digest" to report.inputsDigest,
            ),
        )

    fun decodeReport(bytes: ByteArray): StoredDirReport {
        val doc = WitnessCoordinates.document(bytes)
        val inst = UUID.fromString(requireNotNull(doc["installation_id"] as? String))
        val ws = UUID.fromString(requireNotNull(doc["workspace_id"] as? String))
        val rawParticipants = requireNotNull(doc["participants"] as? List<*>)
        return StoredDirReport(
            evidenceId = UUID.fromString(requireNotNull(doc["evidence_id"] as? String)),
            installation = inst,
            workspaceId = ws,
            holdGeneration = UUID.fromString(requireNotNull(doc["hold_generation"] as? String)),
            holdPosition = UUID.fromString(requireNotNull(doc["hold_position"] as? String)),
            markers = decodeMarkers(ContinuityScope(inst, ws), requireNotNull(doc["markers"] as? Map<*, *>)),
            canonicalReleasePayload = HEX.parseHex(requireNotNull(doc["canonical_release_payload_hex"] as? String)),
            participants = rawParticipants.map { ReportParticipant.fromMap(requireNotNull(it as? Map<*, *>)) },
            manifestDigest = requireNotNull(doc["manifest_digest"] as? String),
            recordedSequence = requireNotNull(doc["recorded_sequence"] as? Long),
            reportOrder = requireNotNull(doc["report_order"] as? Long),
            inputsDigest = requireNotNull(doc["inputs_digest"] as? String),
        )
    }

    fun encodePending(pending: StoredDirPending): ByteArray =
        WitnessCoordinates.encode(
            mapOf(
                "installation_id" to pending.installation.toString(),
                "evidence_id" to pending.evidenceId.toString(),
                "operation_id" to pending.operationId.toString(),
                "site_id" to pending.siteId.toString(),
                "expected_revision" to pending.expectedRevision,
            ),
        )

    fun decodePending(bytes: ByteArray): StoredDirPending {
        val doc = WitnessCoordinates.document(bytes)
        return StoredDirPending(
            installation = UUID.fromString(requireNotNull(doc["installation_id"] as? String)),
            evidenceId = UUID.fromString(requireNotNull(doc["evidence_id"] as? String)),
            operationId = UUID.fromString(requireNotNull(doc["operation_id"] as? String)),
            siteId = UUID.fromString(requireNotNull(doc["site_id"] as? String)),
            expectedRevision = requireNotNull(doc["expected_revision"] as? Long),
        )
    }

    fun encodeConsumed(consumed: StoredDirConsumed): ByteArray =
        WitnessCoordinates.encode(
            mapOf(
                "installation_id" to consumed.installation.toString(),
                "evidence_id" to consumed.evidenceId.toString(),
                "operation_id" to consumed.operationId.toString(),
            ),
        )

    fun decodeConsumed(bytes: ByteArray): StoredDirConsumed {
        val doc = WitnessCoordinates.document(bytes)
        return StoredDirConsumed(
            installation = UUID.fromString(requireNotNull(doc["installation_id"] as? String)),
            evidenceId = UUID.fromString(requireNotNull(doc["evidence_id"] as? String)),
            operationId = UUID.fromString(requireNotNull(doc["operation_id"] as? String)),
        )
    }

    fun encodeMarkers(markers: ParticipantMarkers): Map<String, Any?> =
        mapOf(
            "sequence" to markers.metadata.committedSequence,
            "metadata_epoch" to markers.metadata.epoch,
            "binding_id" to
                markers.metadata.store
                    ?.bindingId
                    ?.toString(),
            "binding_generation" to markers.metadata.store?.generation,
            "content_epoch" to markers.content?.epoch,
        )

    fun decodeMarkers(
        scope: ContinuityScope,
        map: Map<*, *>,
    ): ParticipantMarkers {
        val seq = requireNotNull(map["sequence"] as? Long)
        val metaEpoch = requireNotNull(map["metadata_epoch"] as? Long)
        val binding = (map["binding_id"] as? String)?.let(UUID::fromString)
        val gen = map["binding_generation"] as? Long
        val store = if (binding != null && gen != null) StoreParticipant(binding, gen) else null
        val contentEpoch = map["content_epoch"] as? Long
        val content = store?.let { ContentMarker(scope, it, seq, requireNotNull(contentEpoch)) }
        return ParticipantMarkers(MetadataMarker(scope, seq, metaEpoch, store), content)
    }

    fun inputsDigest(
        installation: UUID,
        workspaceId: UUID,
        holdGeneration: UUID,
        holdPosition: UUID,
        markers: ParticipantMarkers,
        participants: List<ReportParticipant>,
        manifestDigest: String,
    ): String =
        DirectoryCustodyFiles.sha256Hex(
            WitnessCoordinates.encode(
                mapOf(
                    "installation_id" to installation.toString(),
                    "workspace_id" to workspaceId.toString(),
                    "hold_generation" to holdGeneration.toString(),
                    "hold_position" to holdPosition.toString(),
                    "markers" to encodeMarkers(markers),
                    "participants" to participants.map { it.toMap() },
                    "manifest_digest" to manifestDigest,
                ),
            ),
        )
}
