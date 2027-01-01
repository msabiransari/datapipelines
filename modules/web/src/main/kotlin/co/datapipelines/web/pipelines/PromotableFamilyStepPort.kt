package co.datapipelines.web.pipelines

import co.datapipelines.application.lake.LakePromotionCheck
import co.datapipelines.application.lake.ScannedVersion
import co.datapipelines.application.promotion.DesignPromotableFamily
import co.datapipelines.application.promotion.PromotionPayloadJson
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LocalRequirement
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.SaveOutcome
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.WirePin
import co.datapipelines.pages.PortableDesign
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.StepObject
import co.datapipelines.web.api.ApiException
import java.util.UUID

/**
 * The receiver's port of ANY registered portable family over its own codec and storage (#1290 P01a A3): the family decodes,
 * digests, names its pins and saves; nothing here knows which family it is.
 */
@Suppress("TooManyFunctions") // the whole of PromotionStepPort, plus the generic entry's read
class PromotableFamilyStepPort<T : Any>(
    private val promotable: PromotableFamily<T>,
) : PromotionStepPort {
    override val family: FamilyKey = promotable.descriptor.key

    private val storage = checkNotNull(promotable.storage) { "portable family '$family' requires a storage port" }
    private val latestFormat = checkNotNull(promotable.descriptor.highestFormatVersion()) { "portable family '$family' requires a format" }

    @Suppress("UNCHECKED_CAST")
    private fun StepItem.definition(): T = read as T

    /** The entry's JSON document as the family's codec reads it; its identity and number are the entry's own. */
    override fun read(
        workspaceId: UUID,
        entry: PromotionStepShape.Entry,
    ): StepItem {
        val definition = decode(MAPPER.writeValueAsBytes(entry.body), latestFormat)
        refuseOtherIdentity(workspaceId, definition, entry.id, entry.version)
        val recomputed = promotable.digest(definition, latestFormat)
        val declared = entry.body.get("body_hash")?.takeIf { it.isTextual }
        if (declared != null && declared.asText() != recomputed) throw hashMismatch(definition, entry.id, entry.version)
        return itemOf(workspaceId, entry, definition, recomputed)
    }

    /**
     * One generic [entry]: its bytes decoded as they arrived, under the codec's limits, BEFORE anything else reads them; the
     * digest recomputed here against the one sent; the document's own identity and number against the entry's metadata.
     */
    fun read(
        workspaceId: UUID,
        index: Int,
        entry: GenericStepEntry,
    ): StepItem {
        val definition = decode(entry.payloadBytes, entry.formatVersion)
        val recomputed = promotable.digest(definition, entry.formatVersion)
        if (recomputed != entry.bodyHash) throw hashMismatch(definition, entry.legacyId, entry.version)
        refuseOtherIdentity(workspaceId, definition, entry.legacyId, entry.version)
        val scope = OwnerScope.Workspace(workspaceId)
        if (promotable.identity(scope, definition).key != entry.key) throw identityInvalid("key")
        val body = PromotionPayloadJson.read(entry.payloadBytes)
        val wirePins =
            entry.pins.map { pin ->
                WirePin(pin.family, PromotionIdentities.logicalKeyOf(pin.family, pin.id), pin.version, pin.bodyHash)
            }
        val shaped = PromotionStepShape.Entry(index, entry.key, entry.legacyId, entry.version, entry.bodyHash, wirePins, body)
        return itemOf(workspaceId, shaped, definition, recomputed)
    }

    /** The target-local datasources [item]'s release needs. */
    fun datasourcesOf(
        workspaceId: UUID,
        item: StepItem,
    ): List<String> =
        promotable
            .requirements(OwnerScope.Workspace(workspaceId), item.definition())
            .filter { it.kind == LocalRequirement.KIND_DATASOURCE }
            .map { it.name }

    override fun storedVersion(
        workspaceId: UUID,
        id: String,
        version: Int,
    ): StepStoredVersion? {
        val scope = OwnerScope.Workspace(workspaceId)
        return storage.findStoredVersion(scope, scopedKey(scope, id), version)?.let { StepStoredVersion(it.released, it.bodyHash) }
    }

    override fun storedObject(
        workspaceId: UUID,
        id: String,
    ): StepObject? {
        val scope = OwnerScope.Workspace(workspaceId)
        return storage.findPointer(scope, scopedKey(scope, id))?.let { StepObject(it.currentVersion) }
    }

    override fun identityOf(
        workspaceId: UUID,
        key: String,
    ): String? = storage.resolvePinTarget(OwnerScope.Workspace(workspaceId), key)?.let { PromotionIdentities.legacyIdOf(family, it.key) }

    override fun precheck(
        workspaceId: UUID,
        absent: List<StepItem>,
        actor: UUID,
    ): List<StepItem> {
        if (absent.isEmpty()) return absent
        val prepared = storage.precheckAbsent(OwnerScope.Workspace(workspaceId), absent.map { it.definition() }, actor)
        check(prepared.size == absent.size) { "family '$family' prepared ${prepared.size} of ${absent.size} releases" }
        return absent.zip(prepared) { item, done -> item.copy(prepared = done) }
    }

    override fun lockForSave(
        workspaceId: UUID,
        ids: Collection<String>,
    ) {
        val scope = OwnerScope.Workspace(workspaceId)
        storage.lockForSave(scope, ids.map { scopedKey(scope, it) })
    }

    /** The storage port creates the object's row with its first release; this answers whether it will. */
    override fun prepareRow(
        workspaceId: UUID,
        highest: StepItem,
        stored: Boolean,
        actor: UUID,
    ): Boolean = !stored

    override fun land(
        workspaceId: UUID,
        item: StepItem,
        actor: UUID,
    ) {
        val context = SaveContext(OwnerScope.Workspace(workspaceId), actor, item.prepared)
        val outcome = storage.saveRelease(context, item.definition(), item.bodyHash)
        if (outcome is SaveOutcome.Conflict) throw ApiException(outcome.code, outcome.message, outcome.details)
    }

    override fun validateForStaging(
        workspaceId: UUID,
        item: StepItem,
        stagedPipelines: PipelineResolver?,
        stagingValidation: PromotionStagingValidation?,
        registry: PromotableFamilyRegistry?,
    ) {
        if (promotable is DesignPromotableFamily) {
            val overlay = requireNotNull(stagingValidation).designPins(workspaceId)
            promotable.validateTransfer(workspaceId, item.read as PortableDesign, overlay)
        }
    }

    override fun conflict(
        workspaceId: UUID,
        item: StepItem,
    ): RuntimeException =
        ApiException(
            promotable.descriptor.conflictCode(),
            "Release ${item.version} of '${item.name}' is stored on this server with other content. Nothing was saved.",
            linkedMapOf("family" to family.wire, "id" to item.id, "version" to item.version),
        )

    override fun setPointer(
        workspaceId: UUID,
        highest: StepItem,
    ): Boolean {
        val scope = OwnerScope.Workspace(workspaceId)
        return storage.setPointerIfNone(scope, scopedKey(scope, highest.id), highest.version)
    }

    /** #778/#791 — a release the lake reference index scans, whichever port landed it. */
    override fun landed(
        workspaceId: UUID,
        item: StepItem,
    ): LakePromotionCheck.Landed? {
        val scanned = ReleaseFamily.fromWireOrNull(family.wire)?.takeIf(ScannedVersion::covers) ?: return null
        val id = checkNotNull(PromotionStepFamilies.uuidOf(item.id)) { "a scanned family is identified by a UUID" }
        return LakePromotionCheck.Landed(ScannedVersion(workspaceId, scanned, id, item.version), item.name)
    }

    /** A document the codec refuses is the step's `entry_invalid`: the reason is fixed, the document is never echoed. */
    private fun decode(
        bytes: ByteArray,
        formatVersion: Int,
    ): T =
        try {
            promotable.decode(bytes, formatVersion, PromotionWireLimits.CODEC)
        } catch (e: IllegalArgumentException) {
            val refusal = identityInvalid("payload")
            throw ApiException(refusal.code, refusal.message.orEmpty(), refusal.details, e)
        }

    private fun refuseOtherIdentity(
        workspaceId: UUID,
        definition: T,
        id: String,
        version: Int,
    ) {
        val key = promotable.identity(OwnerScope.Workspace(workspaceId), definition).key
        if (PromotionIdentities.legacyIdOf(family, key) != id) throw identityInvalid("id")
        if (promotable.version(definition) != version) throw identityInvalid("version")
    }

    private fun itemOf(
        workspaceId: UUID,
        entry: PromotionStepShape.Entry,
        definition: T,
        hash: String,
    ): StepItem {
        val pins = promotable.declaredPins(OwnerScope.Workspace(workspaceId), definition)
        val keys = pins.mapTo(LinkedHashSet()) { StepPinKey(it.family, it.lookupKey, it.version) }
        return StepItem(entry, hash, promotable.name(definition), keys, definition)
    }

    private fun hashMismatch(
        definition: T,
        id: String,
        version: Int,
    ) = ApiException(
        promotable.descriptor.errorCode("promotion.hash_mismatch"),
        "Release $version of '${promotable.name(definition)}' does not match its hash: its content changed after the hash was " +
            "taken. Promote it again from the source. Nothing was saved.",
        linkedMapOf("family" to family.wire, "id" to id, "version" to version),
    )

    private fun identityInvalid(member: String): ApiException =
        PromotionStepShape.malformed(PromotionStepShape.REASON_ENTRY_INVALID, "family" to family.wire, "path" to member)

    private fun scopedKey(
        scope: OwnerScope,
        id: String,
    ): ScopedObjectKey = ScopedObjectKey(scope, PromotionIdentities.logicalKeyOf(family, id))

    private companion object {
        val MAPPER = PipelineJson.objectMapper()
    }
}
