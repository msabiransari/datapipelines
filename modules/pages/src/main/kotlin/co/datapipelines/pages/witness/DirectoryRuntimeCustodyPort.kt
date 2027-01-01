package co.datapipelines.pages.witness

import co.datapipelines.pages.ContinuityScope
import java.util.HexFormat
import java.util.UUID

/** Server-side dispatch for P4 custody-v1 RPCs on `ordinary.sock` (runtime callers only, except nonmutating `probe`). */
internal object DirectoryExtRpcDispatch {
    private val hex = HexFormat.of()
    private const val WRITER_PROTOCOL_VERSION = 2L

    fun handle(
        custody: DirectoryCustodyExtension,
        op: String,
        req: Map<String, Any?>,
    ): Map<String, Any?> =
        when (op) {
            "probe" -> mapOf("status" to "ok", "version" to WRITER_PROTOCOL_VERSION)
            "find_report" -> handleFind(custody, req)
            "pending" -> mapOf("status" to "ok", "operation_id" to custody.pendingOperation(req.uuid("evidence_id"))?.toString())
            "begin" -> handleBegin(custody, req)
            "step" -> handleStep(custody, req)
            "consume" -> handleConsume(custody, req)
            "reconciled_release" -> handleRelease(custody, req)
            "operation_view" -> handleOpView(custody, req)
            "live_operation" -> handleLiveOp(custody, req)
            "lookup_pin" -> handleLookupPin(custody, req)
            "read_cutover" -> handleCutover(custody)
            "verify_consistency" -> mapOf("status" to "ok", "consistent" to custody.verifyConsistency())
            else -> throw WitnessUnavailableException("Unknown directory RPC op")
        }

    private fun handleFind(
        custody: DirectoryCustodyExtension,
        req: Map<String, Any?>,
    ): Map<String, Any?> {
        val rep = custody.findReport(req.uuid("evidence_id")) ?: return mapOf("status" to "ok", "report" to null)
        return mapOf(
            "status" to "ok",
            "report" to
                mapOf(
                    "evidence_id" to rep.evidenceId.toString(),
                    "installation_id" to rep.installation.toString(),
                    "workspace_id" to rep.workspaceId.toString(),
                    "hold_generation" to rep.holdGeneration.toString(),
                    "hold_position" to rep.holdPosition.toString(),
                    "markers" to DirectoryCustodyCodecs.encodeMarkers(rep.markers),
                    "canonical_release_payload_hex" to hex.formatHex(rep.canonicalReleasePayload),
                    "participants" to rep.participants.map { it.toMap() },
                    "manifest_digest" to rep.manifestDigest,
                    "consumed_by" to rep.consumedBy?.toString(),
                ),
        )
    }

    private fun handleBegin(
        custody: DirectoryCustodyExtension,
        req: Map<String, Any?>,
    ): Map<String, Any?> {
        val repMap = requireNotNull(req["report"] as? Map<*, *>)
        val rep = decodeReportMap(repMap)
        val opId =
            custody.beginReconciliation(
                rep,
                req.uuid("site_id"),
                requireNotNull(req["expected_revision"] as? Long),
                req.uuid("operation_id"),
            )
        return mapOf("status" to "ok", "operation_id" to opId.toString())
    }

    private fun handleStep(
        custody: DirectoryCustodyExtension,
        req: Map<String, Any?>,
    ): Map<String, Any?> {
        custody.recordStep(
            req.uuid("operation_id"),
            requireNotNull(req["key"] as? String),
            hex.parseHex(requireNotNull(req["value_hex"] as? String)),
        )
        return mapOf("status" to "ok")
    }

    private fun handleConsume(
        custody: DirectoryCustodyExtension,
        req: Map<String, Any?>,
    ): Map<String, Any?> {
        custody.consumeReport(req.uuid("evidence_id"), req.uuid("operation_id"))
        return mapOf("status" to "ok")
    }

    private fun handleRelease(
        custody: DirectoryCustodyExtension,
        req: Map<String, Any?>,
    ): Map<String, Any?> {
        val head =
            custody.reconciledRelease(
                req.uuid("evidence_id"),
                req.uuid("operation_id"),
                hex.parseHex(requireNotNull(req["proposed_payload_hex"] as? String)),
            )
        return mapOf(
            "status" to "ok",
            "sequence" to head.sequence,
            "fence" to head.fence,
            "digest" to head.digest,
        )
    }

    private fun handleOpView(
        custody: DirectoryCustodyExtension,
        req: Map<String, Any?>,
    ): Map<String, Any?> {
        val view =
            custody.operationView(
                (req["evidence_id"] as? String)?.let(UUID::fromString),
                (req["operation_id"] as? String)?.let(UUID::fromString),
            ) ?: return mapOf("status" to "ok", "view" to null)
        return mapOf(
            "status" to "ok",
            "view" to
                mapOf(
                    "evidence_id" to view.evidenceId.toString(),
                    "operation_id" to view.operationId?.toString(),
                    "workspace_id" to view.workspaceId.toString(),
                    "site_id" to view.siteId?.toString(),
                    "expected_revision" to view.expectedRevision,
                    "hold_generation" to view.holdGeneration.toString(),
                    "manifest_digest" to view.manifestDigest,
                    "participants" to view.participants.map { it.toMap() },
                    "steps" to view.steps.mapValues { (_, v) -> hex.formatHex(v) },
                    "consumed" to view.consumed,
                    "current" to view.current,
                    "released_at_sequence" to view.releasedAtSequence,
                ),
        )
    }

    private fun handleLiveOp(
        custody: DirectoryCustodyExtension,
        req: Map<String, Any?>,
    ): Map<String, Any?> {
        val live = custody.liveOperation(req.uuid("workspace_id")) ?: return mapOf("status" to "ok", "live" to null)
        return mapOf(
            "status" to "ok",
            "live" to
                mapOf(
                    "evidence_id" to live.evidenceId.toString(),
                    "operation_id" to live.operationId.toString(),
                    "site_id" to live.siteId.toString(),
                    "expected_revision" to live.expectedRevision,
                ),
        )
    }

    private fun handleLookupPin(
        custody: DirectoryCustodyExtension,
        req: Map<String, Any?>,
    ): Map<String, Any?> {
        val pin =
            custody.lookupRegisteredMigrationPin(
                req.uuid("workspace_id"),
                req.uuid("binding_id"),
                requireNotNull(req["binding_generation"] as? Long),
            )
        return mapOf("status" to "ok", "payload_hex" to pin?.let { hex.formatHex(it.encode()) })
    }

    private fun handleCutover(custody: DirectoryCustodyExtension): Map<String, Any?> {
        val cut = custody.readCutover()
        return mapOf("status" to "ok", "cutover_sequence" to cut.sequence, "cutover_digest" to cut.digest)
    }

    internal fun decodeReportMap(map: Map<*, *>): WitnessReportRecord {
        val inst = UUID.fromString(requireNotNull(map["installation_id"] as? String))
        val ws = UUID.fromString(requireNotNull(map["workspace_id"] as? String))
        val participantsRaw = requireNotNull(map["participants"] as? List<*>)
        return WitnessReportRecord(
            evidenceId = UUID.fromString(requireNotNull(map["evidence_id"] as? String)),
            installation = inst,
            workspaceId = ws,
            holdGeneration = UUID.fromString(requireNotNull(map["hold_generation"] as? String)),
            holdPosition = UUID.fromString(requireNotNull(map["hold_position"] as? String)),
            markers = DirectoryCustodyCodecs.decodeMarkers(ContinuityScope(inst, ws), requireNotNull(map["markers"] as? Map<*, *>)),
            canonicalReleasePayload = hex.parseHex(requireNotNull(map["canonical_release_payload_hex"] as? String)),
            participants = participantsRaw.map { ReportParticipant.fromMap(requireNotNull(it as? Map<*, *>)) },
            manifestDigest = requireNotNull(map["manifest_digest"] as? String),
            consumedBy = (map["consumed_by"] as? String)?.let(UUID::fromString),
        )
    }

    private fun Map<String, Any?>.uuid(key: String): UUID = UUID.fromString(requireNotNull(this[key] as? String))
}

/** Client-side runtime reconciliation port communicating with [DirectoryTransitionWriter] over `ordinary.sock`. */
internal class DirectoryRuntimeCustodyPort(
    private val location: WitnessLocation.Directory,
    private val identity: WitnessIdentity,
) : WitnessReconciliationPort {
    private val hex = HexFormat.of()

    override fun findReport(evidenceId: UUID): WitnessReportRecord? {
        val reply = exchangeExtRpc(location.path, mapOf("op" to "find_report", "evidence_id" to evidenceId.toString()))
        val raw = reply["report"] as? Map<*, *> ?: return null
        return DirectoryExtRpcDispatch.decodeReportMap(raw)
    }

    override fun pendingOperation(evidenceId: UUID): UUID? {
        val reply = exchangeExtRpc(location.path, mapOf("op" to "pending", "evidence_id" to evidenceId.toString()))
        return (reply["operation_id"] as? String)?.let(UUID::fromString)
    }

    override fun beginReconciliation(
        report: WitnessReportRecord,
        siteId: UUID,
        expectedRevision: Long,
        operationId: UUID,
    ): UUID {
        val repMap =
            mapOf(
                "evidence_id" to report.evidenceId.toString(),
                "installation_id" to report.installation.toString(),
                "workspace_id" to report.workspaceId.toString(),
                "hold_generation" to report.holdGeneration.toString(),
                "hold_position" to report.holdPosition.toString(),
                "markers" to DirectoryCustodyCodecs.encodeMarkers(report.markers),
                "canonical_release_payload_hex" to hex.formatHex(report.canonicalReleasePayload),
                "participants" to report.participants.map { it.toMap() },
                "manifest_digest" to report.manifestDigest,
                "consumed_by" to report.consumedBy?.toString(),
            )
        val reply =
            exchangeExtRpc(
                location.path,
                mapOf(
                    "op" to "begin",
                    "report" to repMap,
                    "site_id" to siteId.toString(),
                    "expected_revision" to expectedRevision,
                    "operation_id" to operationId.toString(),
                ),
            )
        return UUID.fromString(requireNotNull(reply["operation_id"] as? String))
    }

    override fun recordStep(
        operationId: UUID,
        key: String,
        value: ByteArray,
    ) {
        exchangeExtRpc(
            location.path,
            mapOf(
                "op" to "step",
                "operation_id" to operationId.toString(),
                "key" to key,
                "value_hex" to hex.formatHex(value),
            ),
        )
    }

    override fun consumeReport(
        evidenceId: UUID,
        operationId: UUID,
    ) {
        exchangeExtRpc(
            location.path,
            mapOf(
                "op" to "consume",
                "evidence_id" to evidenceId.toString(),
                "operation_id" to operationId.toString(),
            ),
        )
    }

    override fun reconciledRelease(
        evidenceId: UUID,
        operationId: UUID,
        proposedPayload: ByteArray,
    ): WitnessHead {
        val reply =
            exchangeExtRpc(
                location.path,
                mapOf(
                    "op" to "reconciled_release",
                    "evidence_id" to evidenceId.toString(),
                    "operation_id" to operationId.toString(),
                    "proposed_payload_hex" to hex.formatHex(proposedPayload),
                ),
            )
        return WitnessHead(
            identity,
            requireNotNull(reply["sequence"] as? Long),
            requireNotNull(reply["fence"] as? Long),
            requireNotNull(reply["digest"] as? String),
        )
    }

    override fun operationView(
        evidenceId: UUID?,
        operationId: UUID?,
    ): WitnessOperationView? {
        val reply =
            exchangeExtRpc(
                location.path,
                mapOf(
                    "op" to "operation_view",
                    "evidence_id" to evidenceId?.toString(),
                    "operation_id" to operationId?.toString(),
                ),
            )
        val raw = reply["view"] as? Map<*, *> ?: return null
        val participantsRaw = requireNotNull(raw["participants"] as? List<*>)
        val stepsRaw = requireNotNull(raw["steps"] as? Map<*, *>)
        return WitnessOperationView(
            evidenceId = UUID.fromString(requireNotNull(raw["evidence_id"] as? String)),
            operationId = (raw["operation_id"] as? String)?.let(UUID::fromString),
            workspaceId = UUID.fromString(requireNotNull(raw["workspace_id"] as? String)),
            siteId = (raw["site_id"] as? String)?.let(UUID::fromString),
            expectedRevision = raw["expected_revision"] as? Long,
            holdGeneration = UUID.fromString(requireNotNull(raw["hold_generation"] as? String)),
            manifestDigest = requireNotNull(raw["manifest_digest"] as? String),
            participants = participantsRaw.map { ReportParticipant.fromMap(requireNotNull(it as? Map<*, *>)) },
            steps = stepsRaw.entries.associate { (k, v) -> (k as String) to hex.parseHex(v as String) },
            consumed = requireNotNull(raw["consumed"] as? Boolean),
            current = requireNotNull(raw["current"] as? Boolean),
            releasedAtSequence = raw["released_at_sequence"] as? Long,
        )
    }

    override fun liveOperation(workspaceId: UUID): LiveWorkspaceOperation? {
        val reply = exchangeExtRpc(location.path, mapOf("op" to "live_operation", "workspace_id" to workspaceId.toString()))
        val raw = reply["live"] as? Map<*, *> ?: return null
        return LiveWorkspaceOperation(
            evidenceId = UUID.fromString(requireNotNull(raw["evidence_id"] as? String)),
            operationId = UUID.fromString(requireNotNull(raw["operation_id"] as? String)),
            siteId = UUID.fromString(requireNotNull(raw["site_id"] as? String)),
            expectedRevision = requireNotNull(raw["expected_revision"] as? Long),
        )
    }

    override fun lookupRegisteredMigrationPin(
        workspaceId: UUID,
        bindingId: UUID,
        bindingGeneration: Long,
    ): RegisteredMigrationPin? {
        val reply =
            exchangeExtRpc(
                location.path,
                mapOf(
                    "op" to "lookup_pin",
                    "workspace_id" to workspaceId.toString(),
                    "binding_id" to bindingId.toString(),
                    "binding_generation" to bindingGeneration,
                ),
            )
        val payloadHex = reply["payload_hex"] as? String ?: return null
        return RegisteredMigrationPin.decodePayload(hex.parseHex(payloadHex))
    }

    override fun readCutover(): CutoverPin {
        val reply = exchangeExtRpc(location.path, mapOf("op" to "read_cutover"))
        return CutoverPin(
            sequence = requireNotNull(reply["cutover_sequence"] as? Long),
            digest = reply["cutover_digest"] as? String,
        )
    }

    fun verifyConsistency(): Boolean {
        val reply = exchangeExtRpc(location.path, mapOf("op" to "verify_consistency"))
        return reply["consistent"] == true
    }
}
